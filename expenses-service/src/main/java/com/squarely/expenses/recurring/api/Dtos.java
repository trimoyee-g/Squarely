package com.squarely.expenses.recurring.api;

import com.squarely.expenses.recurring.domain.PaymentObligation;
import com.squarely.expenses.recurring.domain.PaymentObligation.Status;
import com.squarely.expenses.recurring.domain.RecurringRule;
import com.squarely.expenses.recurring.domain.RecurringRule.Cadence;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.LocalDate;

public final class Dtos {
    private Dtos() {}

    public record CreateRecurringRuleRequest(
            @NotNull Long debtorId,
            @NotNull Long creditorId,
            @NotBlank String description,
            @NotBlank String category,
            @NotNull @Positive BigDecimal amount,
            @NotBlank @Size(min = 3, max = 3) String currency,
            @NotNull Cadence cadence,
            Integer intervalDays,                 // required only for CUSTOM
            @NotNull @FutureOrPresent LocalDate firstDueDate) {}

    /** No @FutureOrPresent on nextDueDate here — editing an already-overdue rule
     *  shouldn't be blocked just because its current due date is in the past. */
    public record UpdateRecurringRuleRequest(
            @NotNull Long debtorId,
            @NotNull Long creditorId,
            @NotBlank String description,
            @NotBlank String category,
            @NotNull @Positive BigDecimal amount,
            @NotBlank @Size(min = 3, max = 3) String currency,
            @NotNull Cadence cadence,
            Integer intervalDays,
            @NotNull LocalDate nextDueDate) {}

    public record RuleView(long id, long createdBy, long debtorId, long creditorId, String description, String category,
                           BigDecimal amount, String currency, Cadence cadence, Integer intervalDays,
                           LocalDate nextDueDate, boolean active) {

        public static RuleView of(RecurringRule r) {
            return new RuleView(r.getId(), r.getCreatedBy(), r.getDebtorId(), r.getCreditorId(), r.getDescription(), r.getCategory(),
                    r.getAmount(), r.getCurrency(), r.getCadence(), r.getIntervalDays(),
                    r.getNextDueDate(), r.isActive());
        }
    }

    public record ObligationView(long id, long recurringRuleId, long debtorId, long creditorId, LocalDate dueDate, BigDecimal amount,
                                 String currency, String description, Status status, Long settlementId) {

        public static ObligationView of(PaymentObligation o) {
            return new ObligationView(o.getId(), o.getRecurringRuleId(), o.getDebtorId(), o.getCreditorId(), o.getDueDate(), o.getAmount(),
                    o.getCurrency(), o.getDescription(), o.getStatus(), o.getSettlementId());
        }
    }
}
