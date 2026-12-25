package com.squarely.expenses.ledger.service;

import com.squarely.common.events.Events;
import com.squarely.common.events.Topics;
import com.squarely.outbox.Outbox;
import com.squarely.expenses.group.service.GroupService;
import com.squarely.expenses.ledger.api.Dtos.*;
import com.squarely.expenses.ledger.domain.LedgerEntry;
import com.squarely.expenses.ledger.domain.LedgerEntry.EntryType;
import com.squarely.expenses.ledger.domain.Settlement;
import com.squarely.expenses.ledger.repo.Repos.LedgerRepository;
import com.squarely.expenses.ledger.repo.Repos.SettlementRepository;
import com.squarely.expenses.ledger.settlement.SettlementStateMachine;
import com.squarely.expenses.ledger.settlement.SettlementStateMachine.Action;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;

/**
 * The settlement workflow. Every transition goes through the state machine, runs in one
 * DB transaction, and is guarded by @Version (optimistic lock) plus unique constraints:
 *   - idempotency_key           -> retries don't create duplicate settlements
 *   - @Version on Settlement    -> two concurrent acks can't both win
 *   - unique ledger ref         -> settling can't write two ledger entries
 */
@Service
public class SettlementService {

    private final SettlementRepository settlements;
    private final LedgerRepository ledger;
    private final Outbox outbox;
    private final GroupService groups;

    public SettlementService(SettlementRepository settlements, LedgerRepository ledger,
                             Outbox outbox, GroupService groups) {
        this.settlements = settlements;
        this.ledger = ledger;
        this.outbox = outbox;
        this.groups = groups;
    }

    /**
     * Deliberately NOT @Transactional. A create is a single-row write, so it needs no outer
     * transaction — and having one is actively wrong here: when the concurrent-insert race
     * loses on uq_settlement_idem, Postgres aborts the transaction and Hibernate marks the
     * session unusable ("don't flush the Session after an exception occurs"), so the recovery
     * read below cannot run on it. Without the annotation each repository call gets its own
     * transaction and session, so the loser's failed INSERT dies alone and the replay read
     * runs on a clean one — which is what lets the losers return the winner's settlement
     * instead of a 500. Verified by infra/load/settlement-dedup.js.
     */
    public SettlementView create(CreateSettlementRequest req, long actingUserId, String idempotencyKey) {
        if (req.fromUserId().equals(req.toUserId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payer and receiver must differ");
        }
        requireUser(actingUserId, req.fromUserId(), "Only the payer can create a settlement");
        if (idempotencyKey != null) {
            var existing = settlements.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) return replay(existing.get(), actingUserId);
        }
        if (req.groupId() != null) {
            requireInGroup(req.groupId(), req.fromUserId());
            requireInGroup(req.groupId(), req.toUserId());
        }
        try {
            Settlement s = settlements.saveAndFlush(new Settlement(
                    req.groupId(), req.fromUserId(), req.toUserId(),
                    req.amount(), req.currency().toUpperCase(), idempotencyKey));
            return toView(s);
        } catch (DataIntegrityViolationException race) {
            // Concurrent create with the same key — the other guy won; hand back his row.
            return settlements.findByIdempotencyKey(idempotencyKey).map(s -> replay(s, actingUserId))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate settlement"));
        }
    }

    private SettlementView replay(Settlement existing, long actingUserId) {
        if (actingUserId != existing.getFromUserId()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key already used");
        }
        return toView(existing);
    }

    @Transactional
    public SettlementView claim(long id, long actingUserId, String utr) {
        Settlement s = load(id);
        requireUser(actingUserId, s.getFromUserId(), "Only the payer can claim payment");
        s.setStatus(SettlementStateMachine.next(s.getStatus(), Action.CLAIM));
        s.setClaimedByUserId(actingUserId);
        s.setClaimedAt(Instant.now());
        if (utr != null && !utr.isBlank()) s.setUtr(utr);
        settlements.save(s);
        publish(Topics.PAYMENT_CLAIMED, Long.toString(id), new Events.PaymentClaimed(
                s.getId(), s.getIdempotencyKey(), s.getFromUserId(), s.getToUserId(),
                s.getAmount(), s.getCurrency(), s.getUtr(), s.getClaimedAt()));
        return toView(s);
    }

    @Transactional
    public SettlementView acknowledge(long id, long actingUserId) {
        Settlement s = load(id);
        requireUser(actingUserId, s.getToUserId(), "Only the receiver can acknowledge payment");
        s.setStatus(SettlementStateMachine.next(s.getStatus(), Action.ACKNOWLEDGE));
        s.setAcknowledgedByUserId(actingUserId);
        s.setAcknowledgedAt(Instant.now());
        settlements.save(s);

        // Money is now confirmed → append the settling ledger entry (reduces the debt).
        // Unique ref constraint makes this write idempotent even under retry.
        try {
            ledger.saveAndFlush(new LedgerEntry(s.getGroupId(), s.getToUserId(), s.getFromUserId(),
                    s.getAmount(), s.getCurrency(), EntryType.SETTLEMENT, "SETTLEMENT", s.getId()));
        } catch (DataIntegrityViolationException dup) {
            // Ledger entry for this settlement already exists — no double credit.
        }

        publish(Topics.PAYMENT_ACKNOWLEDGED, Long.toString(id), new Events.PaymentAcknowledged(
                s.getId(), s.getFromUserId(), s.getToUserId(), actingUserId, s.getAcknowledgedAt()));
        return toView(s);
    }

    @Transactional
    public SettlementView dispute(long id, long actingUserId, String reason) {
        Settlement s = load(id);
        requireUser(actingUserId, s.getToUserId(), "Only the receiver can dispute payment");
        s.setStatus(SettlementStateMachine.next(s.getStatus(), Action.DISPUTE));
        s.setDisputeReason(reason);
        s.setDisputedAt(Instant.now());
        settlements.save(s);
        publish(Topics.PAYMENT_DISPUTED, Long.toString(id), new Events.PaymentDisputed(
                s.getId(), s.getFromUserId(), s.getToUserId(), actingUserId, reason, s.getDisputedAt()));
        return toView(s);
    }

    @Transactional(readOnly = true)
    public SettlementView get(long id, long actingUserId) {
        Settlement s = load(id);
        if (actingUserId != s.getFromUserId() && actingUserId != s.getToUserId()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a party to this settlement");
        }
        return toView(s);
    }

    @Transactional(readOnly = true)
    public List<SettlementView> listForUser(long userId) {
        return settlements.findByFromUserIdOrToUserIdOrderByCreatedAtDesc(userId, userId)
                .stream().map(this::toView).toList();
    }

    /**
     * Writes the event to the outbox in this same transaction, so it commits atomically with the
     * settlement transition — a rolled-back or optimistically-locked-out transition leaves no event,
     * and a committed one cannot lose its event to a broker outage. {@link Outbox} / OutboxRelay
     * handle the actual publish.
     */
    private void publish(String topic, String key, Object event) {
        outbox.append(topic, key, event);
    }

    private Settlement load(long id) {
        return settlements.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Settlement not found"));
    }

    private void requireInGroup(long groupId, long userId) {
        if (!groups.isMember(groupId, userId) && !ledger.hasEntriesInGroup(groupId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User " + userId + " is not in this group");
        }
    }

    private void requireUser(long actingUserId, long allowedUserId, String message) {
        if (actingUserId != allowedUserId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
        }
    }

    private SettlementView toView(Settlement s) {
        return new SettlementView(s.getId(), s.getGroupId(), s.getFromUserId(), s.getToUserId(),
                s.getAmount(), s.getCurrency(), s.getStatus(), s.getUtr(),
                s.getClaimedByUserId(), s.getClaimedAt(),
                s.getAcknowledgedByUserId(), s.getAcknowledgedAt(),
                s.getDisputeReason(), s.getDisputedAt(), s.getCreatedAt());
    }
}
