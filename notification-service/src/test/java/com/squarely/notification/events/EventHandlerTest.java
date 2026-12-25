package com.squarely.notification.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.squarely.common.events.Events;
import com.squarely.notification.repo.Repos.NotificationRepository;
import com.squarely.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Who gets told what, per event. The routing here is the whole point of the class. */
@ExtendWith(MockitoExtension.class)
class EventHandlerTest {

    @Mock NotificationService notifications;

    @Mock NotificationRepository repo;
    final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    private void handle(String type, Object event) throws Exception {
        new EventHandler(notifications, repo, json).handle("1-0", type, json.writeValueAsString(event));
    }

    /** Everyone in the split hears about it, payer included — they're a key in the map. */
    @Test
    void expenseAddedNotifiesEveryParticipant() throws Exception {
        var event = new Events.ExpenseAdded(77L, 5L, "Lunch", "food", new BigDecimal("10.00"), "INR",
                1L, Map.of(1L, new BigDecimal("5.00"), 2L, new BigDecimal("5.00")), Instant.now());

        handle(Events.EXPENSE_ADDED, event);

        verify(notifications).notify(eq("1-0"), eq(1L), eq("EXPENSE_ADDED"), contains("Lunch"), eq("EXPENSE"), eq(77L));
        verify(notifications).notify(eq("1-0"), eq(2L), eq("EXPENSE_ADDED"), contains("Lunch"), eq("EXPENSE"), eq(77L));
        verifyNoMoreInteractions(notifications);
    }

    /** Only the receiver is asked to confirm — telling the payer to confirm their own payment is noise. */
    @Test
    void paymentClaimedNotifiesOnlyTheReceiver() throws Exception {
        var event = new Events.PaymentClaimed(9L, "key-1", 1L, 2L,
                new BigDecimal("30.00"), "INR", "UTR123", Instant.now());

        handle(Events.PAYMENT_CLAIMED, event);

        verify(notifications).notify(eq("1-0"), eq(2L), eq("PAYMENT_CLAIMED"), contains("30.00"), eq("SETTLEMENT"), eq(9L));
        verifyNoMoreInteractions(notifications);
    }

    /** The payer is the one waiting on the answer, so acknowledge/dispute go back to them. */
    @Test
    void paymentAcknowledgedNotifiesThePayer() throws Exception {
        var event = new Events.PaymentAcknowledged(9L, 1L, 2L, 2L, Instant.now());

        handle(Events.PAYMENT_ACKNOWLEDGED, event);

        verify(notifications).notify(eq("1-0"), eq(1L), eq("PAYMENT_ACKNOWLEDGED"), contains("confirmed"),
                eq("SETTLEMENT"), eq(9L));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void paymentDisputedNotifiesThePayerWithTheReason() throws Exception {
        var event = new Events.PaymentDisputed(9L, 1L, 2L, 2L, "wrong amount", Instant.now());

        handle(Events.PAYMENT_DISPUTED, event);

        verify(notifications).notify(eq("1-0"), eq(1L), eq("PAYMENT_DISPUTED"), contains("wrong amount"),
                eq("SETTLEMENT"), eq(9L));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void anEventThatWasAlreadyHandledIsSkipped() throws Exception {
        when(repo.existsByEventId("1-0")).thenReturn(true);

        handle(Events.PAYMENT_ACKNOWLEDGED, new Events.PaymentAcknowledged(9L, 1L, 2L, 2L, Instant.now()));

        verifyNoInteractions(notifications);
    }

    @Test
    void anUnknownEventTypeIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> handle("something.else", Map.of()));
    }
}
