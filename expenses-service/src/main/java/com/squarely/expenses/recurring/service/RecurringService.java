package com.squarely.expenses.recurring.service;

import com.squarely.common.events.Events;
import com.squarely.expenses.events.EventPublisher;
import com.squarely.expenses.ledger.api.Dtos.CreateSettlementRequest;
import com.squarely.expenses.ledger.api.Dtos.SettlementView;
import com.squarely.expenses.ledger.service.LedgerService;
import com.squarely.expenses.ledger.service.SettlementService;
import com.squarely.expenses.recurring.RecurrenceCalculator;
import com.squarely.expenses.recurring.api.Dtos.*;
import com.squarely.expenses.recurring.domain.PaymentObligation;
import com.squarely.expenses.recurring.domain.PaymentObligation.Status;
import com.squarely.expenses.recurring.domain.RecurringRule;
import com.squarely.expenses.recurring.domain.RecurringRule.Cadence;
import com.squarely.expenses.recurring.repo.Repos.ObligationRepository;
import com.squarely.expenses.recurring.repo.Repos.RecurringRuleRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;

/**
 * Manages recurring rules and the tick that generates obligations and advances their
 * lifecycle UPCOMING → DUE → OVERDUE. Running the tick twice a day changes nothing.
 */
@Service
public class RecurringService {

    /** How far ahead to pre-create the next obligation so members get an early heads-up. */
    private static final int LOOKAHEAD_DAYS = 7;

    private final RecurringRuleRepository rules;
    private final ObligationRepository obligations;
    private final SettlementService settlements;
    private final LedgerService ledger;
    private final EventPublisher events;

    public RecurringService(RecurringRuleRepository rules, ObligationRepository obligations,
                            SettlementService settlements, LedgerService ledger, EventPublisher events) {
        this.rules = rules;
        this.obligations = obligations;
        this.settlements = settlements;
        this.ledger = ledger;
        this.events = events;
    }

    @Transactional
    public RuleView createRule(long userId, CreateRecurringRuleRequest req) {
        requireValid(userId, req.debtorId(), req.creditorId(), req.cadence(), req.intervalDays());
        return RuleView.of(rules.save(new RecurringRule(userId, req.debtorId(), req.creditorId(),
                req.description(), req.category(), req.amount(), req.currency().toUpperCase(),
                req.cadence(), req.intervalDays(), req.firstDueDate())));
    }

    @Transactional
    public RuleView updateRule(long ruleId, long userId, UpdateRecurringRuleRequest req) {
        RecurringRule rule = loadOwned(ruleId, userId, "Only the creator can edit this rule");
        requireValid(userId, req.debtorId(), req.creditorId(), req.cadence(), req.intervalDays());
        rule.applyUpdate(req.debtorId(), req.creditorId(), req.description(), req.category(), req.amount(),
                req.currency().toUpperCase(), req.cadence(), req.intervalDays(), req.nextDueDate());
        return RuleView.of(rule);
    }

    @Transactional
    public void deactivateRule(long ruleId, long userId) {
        loadOwned(ruleId, userId, "Only the creator can delete this rule").setActive(false);
    }

    @Transactional(readOnly = true)
    public List<RuleView> rulesOf(long userId) {
        return rules.findByDebtorIdOrCreditorId(userId, userId).stream()
                .filter(RecurringRule::isActive).map(RuleView::of).toList();
    }

    /** Includes bills of deleted rules: deleting one stops new bills, it doesn't erase history. */
    @Transactional(readOnly = true)
    public List<ObligationView> obligationsOf(long userId) {
        return obligations.findByDebtorIdOrCreditorIdOrderByDueDateAsc(userId, userId).stream()
                .map(ObligationView::of).toList();
    }

    @Transactional
    public SettlementView settle(long obligationId, long userId) {
        PaymentObligation bill = obligations.findLockedById(obligationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Bill not found"));
        if (userId != bill.getDebtorId()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the person who owes this bill can settle it");
        }
        if (bill.getSettlementId() != null) return settlements.get(bill.getSettlementId(), userId);

        ledger.recordBill(bill.getId(), bill.getDebtorId(), bill.getCreditorId(), bill.getAmount(), bill.getCurrency());
        SettlementView settlement = settlements.create(new CreateSettlementRequest(null, bill.getDebtorId(),
                bill.getCreditorId(), bill.getAmount(), bill.getCurrency()), userId, null);
        bill.settleWith(settlement.id());
        return settlement;
    }

    /** One scheduler tick: generate upcoming obligations, then advance due/overdue states. */
    @Transactional
    public void tick(LocalDate today) {
        if (!rules.tryLockTick()) return;
        generateUpcoming(today);
        advanceStatuses(today);
    }

    private void generateUpcoming(LocalDate today) {
        for (RecurringRule rule : rules.findByActiveTrueAndNextDueDateLessThanEqual(today.plusDays(LOOKAHEAD_DAYS))) {
            LocalDate due = rule.getNextDueDate();
            if (!obligations.existsByRecurringRuleIdAndDueDate(rule.getId(), due)) {
                PaymentObligation bill = obligations.save(new PaymentObligation(rule, due));
                if (due.isAfter(today)) remind(bill);
            }
            // Advance one period so the next tick generates the following obligation.
            rule.setNextDueDate(RecurrenceCalculator.next(rule.getCadence(), rule.getIntervalDays(), due));
        }
    }

    private void advanceStatuses(LocalDate today) {
        for (PaymentObligation bill : obligations.findByStatusInAndDueDateLessThanEqual(
                List.of(Status.UPCOMING, Status.DUE), today)) {
            Status target = bill.getDueDate().isBefore(today) ? Status.OVERDUE : Status.DUE;
            if (bill.getStatus() == target) continue;
            bill.setStatus(target);
            remind(bill);
        }
    }

    private void remind(PaymentObligation bill) {
        events.publishAfterCommit(Events.BILL_REMINDER, new Events.BillReminder(bill.getId(), bill.getStatus().name(),
                bill.getDebtorId(), bill.getCreditorId(), bill.getDescription(), bill.getAmount(),
                bill.getCurrency(), bill.getDueDate()));
    }

    private RecurringRule loadOwned(long ruleId, long userId, String message) {
        RecurringRule rule = rules.findById(ruleId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rule not found"));
        if (rule.getCreatedBy() != userId) throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
        return rule;
    }

    private static void requireValid(long userId, long debtorId, long creditorId, Cadence cadence, Integer intervalDays) {
        if (userId != debtorId && userId != creditorId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You must be part of your own rule");
        }
        if (debtorId == creditorId) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A rule needs two different people");
        }
        if (cadence == Cadence.CUSTOM && (intervalDays == null || intervalDays <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A custom cadence needs a positive number of days");
        }
    }
}
