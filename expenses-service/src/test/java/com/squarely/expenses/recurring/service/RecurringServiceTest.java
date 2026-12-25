package com.squarely.expenses.recurring.service;

import com.squarely.common.events.Events;
import com.squarely.expenses.events.EventPublisher;
import com.squarely.expenses.ledger.service.LedgerService;
import com.squarely.expenses.ledger.service.SettlementService;
import com.squarely.expenses.recurring.api.Dtos.*;
import com.squarely.expenses.recurring.domain.PaymentObligation;
import com.squarely.expenses.recurring.domain.PaymentObligation.Status;
import com.squarely.expenses.recurring.domain.RecurringRule;
import com.squarely.expenses.recurring.domain.RecurringRule.Cadence;
import com.squarely.expenses.recurring.repo.Repos.ObligationRepository;
import com.squarely.expenses.recurring.repo.Repos.RecurringRuleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RecurringServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 1, 10);

    @Mock RecurringRuleRepository rules;
    @Mock ObligationRepository obligations;
    @Mock SettlementService settlements;
    @Mock LedgerService ledger;
    @Mock EventPublisher events;

    RecurringService service;

    @BeforeEach
    void setUp() {
        service = new RecurringService(rules, obligations, settlements, ledger, events);
        lenient().when(rules.tryLockTick()).thenReturn(true);
    }

    private static RecurringRule rule(long id, Cadence cadence, LocalDate nextDue) {
        RecurringRule r = new RecurringRule(9L, 1L, 9L, "Rent", "housing",
                new BigDecimal("1000.00"), "INR", cadence, null, nextDue);
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    private static PaymentObligation bill(LocalDate dueDate, Status status) {
        PaymentObligation o = new PaymentObligation(rule(1L, Cadence.WEEKLY, dueDate), dueDate);
        ReflectionTestUtils.setField(o, "id", 7L);
        o.setStatus(status);
        return o;
    }

    private static UpdateRecurringRuleRequest update(long debtorId, long creditorId, Cadence cadence, Integer days) {
        return new UpdateRecurringRuleRequest(debtorId, creditorId, "New", "cat", new BigDecimal("2000.00"), "usd",
                cadence, days, LocalDate.of(2026, 2, 1));
    }

    private static void assertStatus(int expected, Runnable call) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, call::run).getStatusCode().value());
    }

    private Events.BillReminder published() {
        var event = ArgumentCaptor.forClass(Object.class);
        verify(events).publishAfterCommit(eq(Events.BILL_REMINDER), event.capture());
        return (Events.BillReminder) event.getValue();
    }

    @Test
    void tickGeneratesTheBillRemindsAndAdvancesTheRule() {
        LocalDate due = TODAY.plusDays(2);
        RecurringRule r = rule(1L, Cadence.WEEKLY, due);
        when(rules.findByActiveTrueAndNextDueDateLessThanEqual(any())).thenReturn(List.of(r));
        when(obligations.save(any())).thenReturn(bill(due, Status.UPCOMING));

        service.tick(TODAY);

        verify(obligations).save(argThat(o -> o.getDueDate().equals(due) && o.getDebtorId() == 1L));
        var reminder = published();
        assertEquals("UPCOMING", reminder.status());
        assertEquals(1L, reminder.debtorId());
        assertEquals(9L, reminder.creditorId());
        assertEquals(due.plusWeeks(1), r.getNextDueDate());
    }

    @Test
    void tickMarksAPastDueBillOverdue() {
        PaymentObligation o = bill(TODAY.minusDays(1), Status.UPCOMING);
        when(obligations.findByStatusInAndDueDateLessThanEqual(any(), eq(TODAY))).thenReturn(List.of(o));

        service.tick(TODAY);

        assertEquals(Status.OVERDUE, o.getStatus());
        assertEquals("OVERDUE", published().status());
    }

    @Test
    void tickDoesNotRemindAgainAboutABillAlreadyDue() {
        when(obligations.findByStatusInAndDueDateLessThanEqual(any(), eq(TODAY)))
                .thenReturn(List.of(bill(TODAY, Status.DUE)));

        service.tick(TODAY);

        verifyNoInteractions(events);
    }

    @Test
    void tickDoesNothingWhileAnotherCopyIsRunningIt() {
        when(rules.tryLockTick()).thenReturn(false);

        service.tick(TODAY);

        verifyNoInteractions(obligations, events);
    }

    @Test
    void onlyTheCreatorCanChangeARule() {
        when(rules.findById(1L)).thenReturn(Optional.of(rule(1L, Cadence.WEEKLY, TODAY)));
        assertStatus(403, () -> service.updateRule(1L, 1L, update(1L, 9L, Cadence.WEEKLY, null)));
        assertStatus(403, () -> service.deactivateRule(1L, 1L));
    }

    @Test
    void unknownRulesAre404() {
        when(rules.findById(1L)).thenReturn(Optional.empty());
        assertStatus(404, () -> service.updateRule(1L, 9L, update(1L, 9L, Cadence.WEEKLY, null)));
        assertStatus(404, () -> service.deactivateRule(1L, 9L));
    }

    @Test
    void updateAppliesChangesForTheCreator() {
        RecurringRule r = rule(1L, Cadence.WEEKLY, TODAY);
        when(rules.findById(1L)).thenReturn(Optional.of(r));

        RuleView v = service.updateRule(1L, 9L, update(9L, 2L, Cadence.MONTHLY, null));

        assertEquals("New", r.getDescription());
        assertEquals(Cadence.MONTHLY, r.getCadence());
        assertEquals("USD", v.currency());
        assertEquals(9L, v.debtorId());
        assertEquals(2L, v.creditorId());
    }

    @Test
    void updateRejectsRulesThatCannotWork() {
        when(rules.findById(1L)).thenReturn(Optional.of(rule(1L, Cadence.WEEKLY, TODAY)));
        assertStatus(403, () -> service.updateRule(1L, 9L, update(1L, 2L, Cadence.WEEKLY, null)));
        assertStatus(400, () -> service.updateRule(1L, 9L, update(9L, 9L, Cadence.WEEKLY, null)));
        assertStatus(400, () -> service.updateRule(1L, 9L, update(1L, 9L, Cadence.CUSTOM, null)));
        assertStatus(400, () -> service.updateRule(1L, 9L, update(1L, 9L, Cadence.CUSTOM, 0)));
    }

    @Test
    void deletedRulesDisappearFromTheList() {
        RecurringRule deleted = rule(3L, Cadence.WEEKLY, TODAY);
        when(rules.findById(3L)).thenReturn(Optional.of(deleted));
        when(rules.findByDebtorIdOrCreditorId(9L, 9L)).thenReturn(List.of(rule(1L, Cadence.WEEKLY, TODAY), deleted));

        service.deactivateRule(3L, 9L);

        assertEquals(List.of(1L), service.rulesOf(9L).stream().map(RuleView::id).toList());
    }

    @Test
    void settlingAnUnknownBillIs404() {
        when(obligations.findLockedById(7L)).thenReturn(Optional.empty());
        assertStatus(404, () -> service.settle(7L, 1L));
    }
}
