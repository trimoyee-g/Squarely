package com.squarely.common.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/** The event contract between services: one Redis stream, each entry an ID, a type and a JSON payload. */
public final class Events {
    private Events() {}

    public static final String STREAM = "events";
    /** Stays the same when an event is sent twice, unlike the stream entry's own ID. */
    public static final String ID = "id";
    public static final String TYPE = "type";
    public static final String PAYLOAD = "payload";

    public static final String EXPENSE_ADDED = "expense.added";
    public static final String PAYMENT_CLAIMED = "payment.claimed";
    public static final String PAYMENT_ACKNOWLEDGED = "payment.acknowledged";
    public static final String PAYMENT_DISPUTED = "payment.disputed";
    public static final String BILL_REMINDER = "bill.reminder";

    /** Published by expenses-service when an expense is created. Notify consumes it. */
    public record ExpenseAdded(
            long expenseId,
            long groupId,
            String description,
            String category,
            BigDecimal amount,
            String currency,
            long paidByUserId,
            Map<Long, BigDecimal> splits,   // userId -> owed amount (sums to amount)
            Instant createdAt) {}

    /** Published by expenses-service when a payer claims "I've paid". Notify consumes it. */
    public record PaymentClaimed(
            long settlementId,
            String idempotencyKey,
            long fromUserId,   // payer
            long toUserId,     // receiver who must acknowledge
            BigDecimal amount,
            String currency,
            String utr,        // optional UPI reference, may be null
            Instant claimedAt) {}

    /** Published when the receiver confirms receipt. */
    public record PaymentAcknowledged(
            long settlementId,
            long fromUserId,
            long toUserId,
            long acknowledgedByUserId,
            Instant acknowledgedAt) {}

    /** Published when the receiver rejects/disputes the claim. */
    public record PaymentDisputed(
            long settlementId,
            long fromUserId,
            long toUserId,
            long disputedByUserId,
            String reason,
            Instant disputedAt) {}

    /** Published by expenses-service when a recurring bill is generated, comes due or goes overdue. */
    public record BillReminder(
            long obligationId,
            String status,     // UPCOMING, DUE or OVERDUE
            long debtorId,
            long creditorId,
            String description,
            BigDecimal amount,
            String currency,
            LocalDate dueDate) {}
}
