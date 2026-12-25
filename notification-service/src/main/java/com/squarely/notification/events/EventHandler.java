package com.squarely.notification.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import com.squarely.notification.repo.Repos.NotificationRepository;
import com.squarely.notification.service.NotificationService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Turns cross-service events into per-user notifications. */
@Component
public class EventHandler {

    private final NotificationService notifications;
    private final NotificationRepository repo;
    private final ObjectMapper json;

    public EventHandler(NotificationService notifications, NotificationRepository repo, ObjectMapper json) {
        this.notifications = notifications;
        this.repo = repo;
        this.json = json;
    }

    @Transactional
    public void handle(String eventId, String type, String payload) throws JsonProcessingException {
        if (repo.existsByEventId(eventId)) return;
        switch (String.valueOf(type)) {
            case Events.EXPENSE_ADDED -> onExpenseAdded(eventId, json.readValue(payload, Events.ExpenseAdded.class));
            case Events.PAYMENT_CLAIMED -> onPaymentClaimed(eventId, json.readValue(payload, Events.PaymentClaimed.class));
            case Events.PAYMENT_ACKNOWLEDGED ->
                    onPaymentAcknowledged(eventId, json.readValue(payload, Events.PaymentAcknowledged.class));
            case Events.PAYMENT_DISPUTED -> onPaymentDisputed(eventId, json.readValue(payload, Events.PaymentDisputed.class));
            case Events.BILL_REMINDER -> onBillReminder(eventId, json.readValue(payload, Events.BillReminder.class));
            default -> throw new IllegalArgumentException("Unknown event type: " + type);
        }
    }

    private void onExpenseAdded(String eventId, Events.ExpenseAdded e) {
        String msg = "New expense '%s': %s %s".formatted(e.description(), e.currency(), e.amount());
        // Everyone involved in the split, including the payer.
        e.splits().keySet().forEach(userId ->
                notifications.notify(eventId, userId, "EXPENSE_ADDED", msg, "EXPENSE", e.expenseId()));
    }

    private void onPaymentClaimed(String eventId, Events.PaymentClaimed e) {
        String msg = "Payment of %s %s claimed — please confirm you received it."
                .formatted(e.currency(), e.amount());
        notifications.notify(eventId, e.toUserId(), "PAYMENT_CLAIMED", msg, "SETTLEMENT", e.settlementId());
    }

    private void onPaymentAcknowledged(String eventId, Events.PaymentAcknowledged e) {
        notifications.notify(eventId, e.fromUserId(), "PAYMENT_ACKNOWLEDGED",
                "Your payment was confirmed by the receiver.", "SETTLEMENT", e.settlementId());
    }

    private void onPaymentDisputed(String eventId, Events.PaymentDisputed e) {
        notifications.notify(eventId, e.fromUserId(), "PAYMENT_DISPUTED",
                "Your payment was disputed: " + e.reason(), "SETTLEMENT", e.settlementId());
    }

    private void onBillReminder(String eventId, Events.BillReminder e) {
        String bill = "%s (%s %s)".formatted(e.description(), e.currency(), e.amount());
        String msg = switch (e.status()) {
            case "UPCOMING" -> "Upcoming: %s due %s".formatted(bill, e.dueDate());
            case "DUE" -> "Due today: " + bill;
            case "OVERDUE" -> "Overdue: " + bill;
            default -> throw new IllegalArgumentException("Unknown bill status: " + e.status());
        };
        String type = e.status().equals("OVERDUE") ? "PAYMENT_OVERDUE" : "PAYMENT_DUE";
        for (long userId : new long[] {e.debtorId(), e.creditorId()}) {
            notifications.notify(eventId, userId, type, msg, "OBLIGATION", e.obligationId());
        }
    }
}
