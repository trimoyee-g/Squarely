package com.squarely.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface OutboxRepository extends JpaRepository<OutboxEntry, Long> {

    /**
     * Oldest-first, bounded batch, locked with {@code FOR UPDATE SKIP LOCKED} so concurrent relay
     * replicas each grab a disjoint set of rows instead of double-sending. The locks live until the
     * caller's transaction commits, so {@link OutboxRelay#flush()} must run the whole drain in one tx.
     */
    @Query(value = "select * from outbox where failed_at is null order by id limit 100 for update skip locked",
           nativeQuery = true)
    List<OutboxEntry> lockPendingBatch();
}
