package com.squarely.expenses.recurring.repo;

import com.squarely.expenses.recurring.domain.PaymentObligation;
import com.squarely.expenses.recurring.domain.PaymentObligation.Status;
import com.squarely.expenses.recurring.domain.RecurringRule;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public final class Repos {
    private Repos() {}

    public interface RecurringRuleRepository extends JpaRepository<RecurringRule, Long> {
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        List<RecurringRule> findByActiveTrueAndNextDueDateLessThanEqual(LocalDate date);
        List<RecurringRule> findByDebtorIdOrCreditorId(Long debtorId, Long creditorId);

        @Query(value = "select pg_try_advisory_xact_lock(hashtext('recurring-tick'))", nativeQuery = true)
        boolean tryLockTick();
    }

    public interface ObligationRepository extends JpaRepository<PaymentObligation, Long> {
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        List<PaymentObligation> findByStatusInAndDueDateLessThanEqual(List<Status> statuses, LocalDate date);
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        Optional<PaymentObligation> findLockedById(Long id);
        List<PaymentObligation> findByDebtorIdOrCreditorIdOrderByDueDateAsc(Long debtorId, Long creditorId);
        boolean existsByRecurringRuleIdAndDueDate(Long recurringRuleId, LocalDate dueDate);
    }
}
