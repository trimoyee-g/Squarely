package com.squarely.expenses.recurring.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/** A recurring obligation like rent or maintenance. The scheduler generates the next
 *  {@link PaymentObligation} from this and advances {@code nextDueDate}. */
@Entity
@Table(name = "recurring_rules")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecurringRule {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    @Column(name = "debtor_id", nullable = false)
    private Long debtorId;

    @Column(name = "creditor_id", nullable = false)
    private Long creditorId;

    @Column(nullable = false)
    private String description;

    @Column(nullable = false)
    private String category;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Cadence cadence;

    /** Only used when cadence = CUSTOM. */
    @Column(name = "interval_days")
    private Integer intervalDays;

    @Setter
    @Column(name = "next_due_date", nullable = false)
    private LocalDate nextDueDate;

    @Setter
    @Column(nullable = false)
    private boolean active = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    public enum Cadence { WEEKLY, MONTHLY, CUSTOM }

    public RecurringRule(Long createdBy, Long debtorId, Long creditorId, String description, String category,
                         BigDecimal amount, String currency, Cadence cadence, Integer intervalDays,
                         LocalDate firstDueDate) {
        this.createdBy = createdBy;
        applyUpdate(debtorId, creditorId, description, category, amount, currency, cadence, intervalDays, firstDueDate);
    }

    /** Edits everything except id/createdBy/active — those are identity/ownership,
     *  not editable fields. Obligations already generated keep their original amounts and people;
     *  this only affects what the next tick generates. */
    public void applyUpdate(Long debtorId, Long creditorId, String description, String category, BigDecimal amount,
                            String currency, Cadence cadence, Integer intervalDays, LocalDate nextDueDate) {
        this.debtorId = debtorId;
        this.creditorId = creditorId;
        this.description = description;
        this.category = category;
        this.amount = amount;
        this.currency = currency;
        this.cadence = cadence;
        this.intervalDays = intervalDays;
        this.nextDueDate = nextDueDate;
    }
}
