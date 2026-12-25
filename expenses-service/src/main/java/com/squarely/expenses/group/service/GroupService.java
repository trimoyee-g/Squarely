package com.squarely.expenses.group.service;

import com.squarely.common.events.Events;
import com.squarely.common.events.Topics;
import com.squarely.outbox.Outbox;
import com.squarely.expenses.group.api.Dtos.*;
import com.squarely.expenses.group.client.UserDirectory;
import com.squarely.expenses.group.domain.Expense;
import com.squarely.expenses.group.domain.ExpenseGroup;
import com.squarely.expenses.group.domain.GroupMember;
import com.squarely.expenses.group.domain.GroupMember.Role;
import com.squarely.expenses.group.repo.Repos.*;
import com.squarely.expenses.group.split.SplitCalculator;
import com.squarely.expenses.ledger.service.LedgerService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class GroupService {

    private final GroupRepository groups;
    private final MemberRepository members;
    private final ExpenseRepository expenses;
    private final LedgerService ledger;
    private final Outbox outbox;
    private final UserDirectory users;

    public GroupService(GroupRepository groups, MemberRepository members,
            ExpenseRepository expenses, LedgerService ledger, Outbox outbox, UserDirectory users) {
        this.groups = groups;
        this.members = members;
        this.expenses = expenses;
        this.ledger = ledger;
        this.outbox = outbox;
        this.users = users;
    }

    @Transactional
    public GroupView createGroup(long userId, CreateGroupRequest req) {
        String username = users.usernameForId(userId);
        if (username == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown user");
        }
        ExpenseGroup group;
        try {
            group = groups.save(new ExpenseGroup(req.name(), userId));
        } catch (DataIntegrityViolationException e) {
            // unique(created_by, name) — this user already has a group by that name
            throw new ResponseStatusException(HttpStatus.CONFLICT, "You already have a group named \"" + req.name() + "\"");
        }
        members.save(new GroupMember(group.getId(), userId, username, Role.OWNER));
        return new GroupView(group.getId(), group.getName(), group.getCreatedBy(), 1);
    }

    @Transactional(readOnly = true)
    public List<GroupView> listMyGroups(long userId) {
        return members.findByUserId(userId).stream()
                .map(m -> groups.findById(m.getGroupId()).orElseThrow())
                .map(g -> new GroupView(g.getId(), g.getName(), g.getCreatedBy(),
                        members.findByGroupId(g.getId()).size()))
                .toList();
    }

    @Transactional
    public MemberView addMember(long requesterId, long groupId, AddMemberRequest req) {
        requireMember(groupId, requesterId);
        Role role = req.role() == null ? Role.MEMBER : req.role();
        long userId = users.idForUsername(req.username());
        try {
            GroupMember m = members.save(new GroupMember(groupId, userId, req.username(), role));
            return new MemberView(m.getUserId(), m.getUsername(), m.getRole(), m.getJoinedAt());
        } catch (DataIntegrityViolationException e) {
            // unique(group_id, user_id) — already a member
            throw new ResponseStatusException(HttpStatus.CONFLICT, "User is already a member");
        }
    }

    @Transactional(readOnly = true)
    public List<MemberView> listMembers(long requesterId, long groupId) {
        requireMember(groupId, requesterId);
        return members.findByGroupId(groupId).stream()
                .map(m -> new MemberView(m.getUserId(), m.getUsername(), m.getRole(), m.getJoinedAt()))
                .toList();
    }

    @Transactional
    public void removeMember(long requesterId, long groupId, String username) {
        requireOwner(groupId, requesterId);
        members.findByGroupIdAndUsername(groupId, username).ifPresent(members::delete);
    }

    @Transactional
    public ExpenseView addExpense(long userId, long groupId, CreateExpenseRequest req) {
        requireMember(groupId, userId);
        Map<String, Long> nameToId = memberIdsByName(groupId);

        long paidById = memberId(nameToId, req.paidBy());
        Map<Long, BigDecimal> participants = new HashMap<>();
        req.participants().forEach((name, value) -> participants.put(memberId(nameToId, name), value));

        Map<Long, BigDecimal> owed = SplitCalculator.compute(req.amount(), req.splitType(), participants);

        Expense expense = new Expense(groupId, req.description(), req.category(), req.amount(),
                req.currency().toUpperCase(), paidById, req.splitType(), userId);
        owed.forEach(expense::addSplit);
        Expense saved = expenses.save(expense);

        var added = new Events.ExpenseAdded(
                saved.getId(), groupId, saved.getDescription(), saved.getCategory(),
                saved.getAmount(), saved.getCurrency(), saved.getPaidByUserId(),
                owed, Instant.now());
        ledger.recordExpense(added);
        publish(Topics.EXPENSE_ADDED, Long.toString(groupId), added);

        return toView(saved, owed, invert(nameToId));
    }

    @Transactional(readOnly = true)
    public List<ExpenseView> listExpenses(long userId, long groupId) {
        requireMember(groupId, userId);
        Map<Long, String> names = memberNamesById(groupId);
        return expenses.findByGroupIdOrderByCreatedAtDesc(groupId).stream()
                .map(e -> toView(e, splitsOf(e), names))
                .toList();
    }

    @Transactional(readOnly = true)
    public ExpenseView getExpense(long userId, long expenseId) {
        Expense e = expenses.findById(expenseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        requireMember(e.getGroupId(), userId);
        return toView(e, splitsOf(e), memberNamesById(e.getGroupId()));
    }

    /**
     * Writes the event to the outbox in this same transaction, so it commits
     * atomically with the
     * expense — a rolled-back expense leaves no event, and a committed one cannot
     * lose its event to
     * a broker outage. {@link Outbox} / OutboxRelay handle the actual publish.
     */
    private void publish(String topic, String key, Object event) {
        outbox.append(topic, key, event);
    }

    public boolean isMember(long groupId, long userId) {
        return members.existsByGroupIdAndUserId(groupId, userId);
    }

    public void requireMember(long groupId, long userId) {
        if (!isMember(groupId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "User " + userId + " is not a group member");
        }
    }

    private void requireOwner(long groupId, long userId) {
        Role role = members.findByGroupIdAndUserId(groupId, userId)
                .map(GroupMember::getRole)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "User " + userId + " is not a group member"));
        if (role != Role.OWNER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the group owner can remove members");
        }
    }

    private Map<String, Long> memberIdsByName(long groupId) {
        return members.findByGroupId(groupId).stream()
                .collect(Collectors.toMap(GroupMember::getUsername, GroupMember::getUserId));
    }

    private Map<Long, String> memberNamesById(long groupId) {
        return members.findByGroupId(groupId).stream()
                .collect(Collectors.toMap(GroupMember::getUserId, GroupMember::getUsername));
    }

    /** Resolve a username that must be a member of this group, else 403. */
    private long memberId(Map<String, Long> nameToId, String username) {
        Long id = nameToId.get(username);
        if (id == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, username + " is not a group member");
        }
        return id;
    }

    private static Map<Long, String> invert(Map<String, Long> nameToId) {
        return nameToId.entrySet().stream().collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey));
    }

    private Map<Long, BigDecimal> splitsOf(Expense e) {
        return e.getSplits().stream().collect(Collectors.toMap(
                s -> s.getUserId(), s -> s.getOwedAmount()));
    }

    private ExpenseView toView(Expense e, Map<Long, BigDecimal> splits, Map<Long, String> names) {
        Map<String, BigDecimal> byName = splits.entrySet().stream()
                .collect(Collectors.toMap(en -> name(names, en.getKey()), Map.Entry::getValue));
        return new ExpenseView(e.getId(), e.getGroupId(), e.getDescription(), e.getCategory(),
                e.getAmount(), e.getCurrency(), name(names, e.getPaidByUserId()), e.getSplitType(),
                name(names, e.getCreatedBy()), e.getCreatedAt(), byName);
    }

    // ponytail: a split can reference someone who has since left the group
    // (membership deleted,
    // split row kept) — fall back to a stable label rather than dropping/NPEing on
    // the view.
    private static String name(Map<Long, String> names, long userId) {
        return names.getOrDefault(userId, "user:" + userId);
    }
}
