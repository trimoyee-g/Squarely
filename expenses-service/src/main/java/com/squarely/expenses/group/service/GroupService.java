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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
        ExpenseGroup group;
        try {
            group = groups.save(new ExpenseGroup(req.name(), userId));
        } catch (DataIntegrityViolationException e) {
            // unique(created_by, name) — this user already has a group by that name
            throw new ResponseStatusException(HttpStatus.CONFLICT, "You already have a group named \"" + req.name() + "\"");
        }
        members.save(new GroupMember(group.getId(), userId, Role.OWNER));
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

    public MemberView addMember(long requesterId, long groupId, AddMemberRequest req) {
        requireMember(groupId, requesterId);
        Role role = req.role() == null ? Role.MEMBER : req.role();
        long userId = users.idForUsername(req.username());
        try {
            GroupMember m = members.save(new GroupMember(groupId, userId, role));
            return new MemberView(m.getUserId(), m.getRole(), m.getJoinedAt());
        } catch (DataIntegrityViolationException e) {
            // unique(group_id, user_id) — already a member
            throw new ResponseStatusException(HttpStatus.CONFLICT, "User is already a member");
        }
    }

    @Transactional(readOnly = true)
    public List<MemberView> listMembers(long requesterId, long groupId) {
        requireMember(groupId, requesterId);
        return members.findByGroupId(groupId).stream()
                .map(m -> new MemberView(m.getUserId(), m.getRole(), m.getJoinedAt()))
                .toList();
    }

    @Transactional
    public void removeMember(long requesterId, long groupId, long userId) {
        requireOwner(groupId, requesterId);
        members.findByGroupIdAndUserId(groupId, userId).ifPresent(members::delete);
    }

    @Transactional
    public ExpenseView addExpense(long userId, long groupId, CreateExpenseRequest req) {
        requireMember(groupId, userId);
        requireAllMembers(groupId, req);

        Map<Long, BigDecimal> owed = SplitCalculator.compute(req.amount(), req.splitType(), req.participants());

        Expense expense = new Expense(groupId, req.description(), req.category(), req.amount(),
                req.currency().toUpperCase(), req.paidBy(), req.splitType(), userId);
        owed.forEach(expense::addSplit);
        Expense saved = expenses.save(expense);

        var added = new Events.ExpenseAdded(
                saved.getId(), groupId, saved.getDescription(), saved.getCategory(),
                saved.getAmount(), saved.getCurrency(), saved.getPaidByUserId(),
                owed, Instant.now());
        ledger.recordExpense(added);
        publish(Topics.EXPENSE_ADDED, Long.toString(groupId), added);

        return toView(saved, owed);
    }

    @Transactional(readOnly = true)
    public List<ExpenseView> listExpenses(long userId, long groupId) {
        requireMember(groupId, userId);
        return expenses.findByGroupIdOrderByCreatedAtDesc(groupId).stream()
                .map(e -> toView(e, splitsOf(e)))
                .toList();
    }

    @Transactional(readOnly = true)
    public ExpenseView getExpense(long userId, long expenseId) {
        Expense e = expenses.findById(expenseId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        requireMember(e.getGroupId(), userId);
        return toView(e, splitsOf(e));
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

    private void requireAllMembers(long groupId, CreateExpenseRequest req) {
        Set<Long> outsiders = new HashSet<>(req.participants().keySet());
        outsiders.add(req.paidBy());
        members.findByGroupId(groupId).forEach(m -> outsiders.remove(m.getUserId()));
        if (!outsiders.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not group members: " + outsiders);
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

    private Map<Long, BigDecimal> splitsOf(Expense e) {
        return e.getSplits().stream().collect(Collectors.toMap(
                s -> s.getUserId(), s -> s.getOwedAmount()));
    }

    private ExpenseView toView(Expense e, Map<Long, BigDecimal> splits) {
        return new ExpenseView(e.getId(), e.getGroupId(), e.getDescription(), e.getCategory(),
                e.getAmount(), e.getCurrency(), e.getPaidByUserId(), e.getSplitType(),
                e.getCreatedBy(), e.getCreatedAt(), splits);
    }
}
