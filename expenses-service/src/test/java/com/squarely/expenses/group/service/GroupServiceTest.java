package com.squarely.expenses.group.service;

import com.squarely.common.events.Topics;
import com.squarely.expenses.group.api.Dtos.*;
import com.squarely.expenses.group.client.UserDirectory;
import com.squarely.expenses.group.domain.Expense;
import com.squarely.expenses.group.domain.ExpenseGroup;
import com.squarely.expenses.group.domain.GroupMember;
import com.squarely.expenses.group.domain.GroupMember.Role;
import com.squarely.expenses.group.repo.Repos.*;
import com.squarely.expenses.group.split.SplitType;
import com.squarely.expenses.ledger.service.LedgerService;
import com.squarely.outbox.Outbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GroupServiceTest {

    @Mock GroupRepository groups;
    @Mock MemberRepository members;
    @Mock ExpenseRepository expenses;
    @Mock LedgerService ledger;
    @Mock Outbox outbox;
    @Mock UserDirectory users;

    GroupService service;

    @BeforeEach
    void setUp() {
        service = new GroupService(groups, members, expenses, ledger, outbox, users);
    }

    private static ExpenseGroup groupWithId(long id, String name, long owner) {
        ExpenseGroup g = new ExpenseGroup(name, owner);
        ReflectionTestUtils.setField(g, "id", id);
        return g;
    }

    /** Members of group 5: u1 (owner) and u2. */
    private static List<GroupMember> twoMembers(long groupId) {
        return List.of(new GroupMember(groupId, 1L, "u1", Role.OWNER),
                       new GroupMember(groupId, 2L, "u2", Role.MEMBER));
    }

    @Test
    void createGroupPersistsGroupAndOwnerMember() {
        when(groups.save(any())).thenReturn(groupWithId(10L, "Flat", 1L));
        when(users.usernameForId(1L)).thenReturn("u1");

        GroupView v = service.createGroup(1L, new CreateGroupRequest("Flat"));

        assertEquals(10L, v.id());
        assertEquals(1, v.memberCount());
        verify(members).save(argThat(m ->
                m.getRole() == Role.OWNER && m.getUserId() == 1L && "u1".equals(m.getUsername())));
    }

    /** An expense with its splits already attached, as listExpenses/getExpense read them back. */
    private static Expense expenseWithId(long id, long groupId) {
        Expense e = new Expense(groupId, "Lunch", "food", new BigDecimal("10.00"),
                "INR", 1L, SplitType.EQUAL, 1L);
        ReflectionTestUtils.setField(e, "id", id);
        e.addSplit(1L, new BigDecimal("5.00"));
        e.addSplit(2L, new BigDecimal("5.00"));
        return e;
    }

    @Test
    void listMyGroupsReturnsEachGroupWithItsMemberCount() {
        when(members.findByUserId(1L)).thenReturn(List.of(new GroupMember(10L, 1L, "u1", Role.OWNER)));
        when(groups.findById(10L)).thenReturn(java.util.Optional.of(groupWithId(10L, "Flat", 1L)));
        when(members.findByGroupId(10L)).thenReturn(twoMembers(10L));

        var views = service.listMyGroups(1L);

        assertEquals(1, views.size());
        assertEquals("Flat", views.get(0).name());
        assertEquals(2, views.get(0).memberCount());
    }

    @Test
    void addMemberRequiresRequesterIsMember() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(false);
        var ex = assertThrows(ResponseStatusException.class,
                () -> service.addMember(1L, 5L, new AddMemberRequest("bob", Role.MEMBER)));
        assertEquals(403, ex.getStatusCode().value());
    }

    @Test
    void addMemberDefaultsRoleToMemberWhenNull() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(users.idForUsername("bob")).thenReturn(2L);
        when(members.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MemberView v = service.addMember(1L, 5L, new AddMemberRequest("bob", null));
        assertEquals(Role.MEMBER, v.role());
        assertEquals("bob", v.username());
    }

    @Test
    void addMemberMapsDuplicateToConflict() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(users.idForUsername("bob")).thenReturn(2L);
        when(members.save(any())).thenThrow(new DataIntegrityViolationException("dup"));
        var ex = assertThrows(ResponseStatusException.class,
                () -> service.addMember(1L, 5L, new AddMemberRequest("bob", Role.MEMBER)));
        assertEquals(409, ex.getStatusCode().value());
    }

    @Test
    void addExpenseRejectsWhenAParticipantIsNotAMember() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(members.findByGroupId(5L)).thenReturn(twoMembers(5L));   // u1, u2 only

        var req = new CreateExpenseRequest("Lunch", "food", new BigDecimal("10.00"),
                "inr", "u1", SplitType.EQUAL, Map.of("u1", BigDecimal.ZERO, "u99", BigDecimal.ZERO));
        assertThrows(ResponseStatusException.class, () -> service.addExpense(1L, 5L, req));
    }

    @Test
    void addExpenseComputesSplitsSavesAndEmitsEvent() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(members.findByGroupId(5L)).thenReturn(twoMembers(5L));
        when(expenses.save(any())).thenAnswer(inv -> {
            Expense e = inv.getArgument(0);
            ReflectionTestUtils.setField(e, "id", 77L);
            return e;
        });

        var req = new CreateExpenseRequest("Lunch", "food", new BigDecimal("10.00"),
                "inr", "u1", SplitType.EQUAL, Map.of("u1", BigDecimal.ZERO, "u2", BigDecimal.ZERO));
        ExpenseView v = service.addExpense(1L, 5L, req);

        assertEquals(77L, v.id());
        assertEquals("INR", v.currency());   // normalized to upper-case
        assertEquals("u1", v.paidBy());
        // splits are keyed by username and sum back to the total
        assertEquals(Map.of("u1", new BigDecimal("5.00"), "u2", new BigDecimal("5.00")), v.splits());
        verify(ledger).recordExpense(any());
        verify(outbox).append(eq(Topics.EXPENSE_ADDED), eq("5"), any());
    }

    @Test
    void getExpenseNotFoundThrows404() {
        when(expenses.findById(1L)).thenReturn(java.util.Optional.empty());
        var ex = assertThrows(ResponseStatusException.class, () -> service.getExpense(1L, 1L));
        assertEquals(404, ex.getStatusCode().value());
    }

    @Test
    void removeMemberRejectsNonMemberRequester() {
        when(members.findByGroupIdAndUserId(5L, 1L)).thenReturn(java.util.Optional.empty());
        var ex = assertThrows(ResponseStatusException.class, () -> service.removeMember(1L, 5L, "u2"));
        assertEquals(403, ex.getStatusCode().value());
        verify(members, never()).delete(any());
    }

    /** Only the owner is the admin — a plain member cannot remove anyone. */
    @Test
    void removeMemberRejectsNonOwnerMember() {
        when(members.findByGroupIdAndUserId(5L, 3L))
                .thenReturn(java.util.Optional.of(new GroupMember(5L, 3L, "u3", Role.MEMBER)));
        var ex = assertThrows(ResponseStatusException.class, () -> service.removeMember(3L, 5L, "u2"));
        assertEquals(403, ex.getStatusCode().value());
        verify(members, never()).delete(any());
    }

    @Test
    void removeMemberDeletesTheMembershipWhenRequesterIsOwner() {
        GroupMember target = new GroupMember(5L, 2L, "u2", Role.MEMBER);
        when(members.findByGroupIdAndUserId(5L, 1L))
                .thenReturn(java.util.Optional.of(new GroupMember(5L, 1L, "u1", Role.OWNER)));
        when(members.findByGroupIdAndUsername(5L, "u2")).thenReturn(java.util.Optional.of(target));

        service.removeMember(1L, 5L, "u2");
        verify(members).delete(target);
    }

    /** Removing someone who isn't in the group is a no-op, not a 404. */
    @Test
    void removeMemberIsQuietWhenTheUserIsNotAMember() {
        when(members.findByGroupIdAndUserId(5L, 1L))
                .thenReturn(java.util.Optional.of(new GroupMember(5L, 1L, "u1", Role.OWNER)));
        when(members.findByGroupIdAndUsername(5L, "u2")).thenReturn(java.util.Optional.empty());

        service.removeMember(1L, 5L, "u2");
        verify(members, never()).delete(any());
    }

    @Test
    void listExpensesRequiresMembership() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(false);
        var ex = assertThrows(ResponseStatusException.class, () -> service.listExpenses(1L, 5L));
        assertEquals(403, ex.getStatusCode().value());
    }

    @Test
    void listExpensesReturnsExpensesWithTheirSplits() {
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(members.findByGroupId(5L)).thenReturn(twoMembers(5L));
        when(expenses.findByGroupIdOrderByCreatedAtDesc(5L))
                .thenReturn(List.of(expenseWithId(77L, 5L)));

        var views = service.listExpenses(1L, 5L);

        assertEquals(1, views.size());
        assertEquals(77L, views.get(0).id());
        assertEquals(Map.of("u1", new BigDecimal("5.00"), "u2", new BigDecimal("5.00")), views.get(0).splits());
    }

    @Test
    void getExpenseRejectsNonMemberOfTheOwningGroup() {
        when(expenses.findById(77L)).thenReturn(java.util.Optional.of(expenseWithId(77L, 5L)));
        when(members.existsByGroupIdAndUserId(5L, 9L)).thenReturn(false);

        var ex = assertThrows(ResponseStatusException.class, () -> service.getExpense(9L, 77L));
        assertEquals(403, ex.getStatusCode().value());
    }

    @Test
    void getExpenseReturnsExpenseForAMember() {
        when(expenses.findById(77L)).thenReturn(java.util.Optional.of(expenseWithId(77L, 5L)));
        when(members.existsByGroupIdAndUserId(5L, 1L)).thenReturn(true);
        when(members.findByGroupId(5L)).thenReturn(twoMembers(5L));

        ExpenseView v = service.getExpense(1L, 77L);
        assertEquals(77L, v.id());
        assertEquals(2, v.splits().size());
    }

}
