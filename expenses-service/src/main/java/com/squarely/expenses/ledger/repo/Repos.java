package com.squarely.expenses.ledger.repo;

import com.squarely.expenses.ledger.domain.LedgerEntry;
import com.squarely.expenses.ledger.domain.Settlement;
import com.squarely.expenses.ledger.settlement.SettlementStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public final class Repos {
    private Repos() {}

    public interface LedgerRepository extends JpaRepository<LedgerEntry, Long> {
        List<LedgerEntry> findByGroupId(Long groupId);
        List<LedgerEntry> findByDebtorIdOrCreditorId(Long debtorId, Long creditorId);

        @Query("select count(e) > 0 from LedgerEntry e where e.groupId = :groupId "
                + "and (e.debtorId = :userId or e.creditorId = :userId)")
        boolean hasEntriesInGroup(@Param("groupId") long groupId, @Param("userId") long userId);
    }

    public interface SettlementRepository extends JpaRepository<Settlement, Long> {
        Optional<Settlement> findByIdempotencyKey(String idempotencyKey);
        List<Settlement> findByFromUserIdOrToUserIdOrderByCreatedAtDesc(Long fromUserId, Long toUserId);
        List<Settlement> findByGroupIdOrderByCreatedAtDesc(Long groupId);
        List<Settlement> findByStatusAndFromUserIdOrStatusAndToUserId(
                SettlementStatus s1, Long fromUserId, SettlementStatus s2, Long toUserId);
    }
}
