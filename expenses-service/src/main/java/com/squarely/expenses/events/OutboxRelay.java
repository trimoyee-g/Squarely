package com.squarely.expenses.events;

import com.squarely.common.events.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStreamCommands.TrimOptions;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Moves committed events from the outbox to the Redis stream. A row is deleted only after Redis
 * accepts it, so a crash in between sends it again with the same event ID and never loses it.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final XAddOptions CAPPED = XAddOptions.trim(TrimOptions.maxLen(10_000).approximate());
    private static final int BATCH_SIZE = 100;

    private final JdbcClient db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transaction;

    record PendingEvent(long id, UUID eventId, String type, String payload) {}

    public OutboxRelay(JdbcClient db, StringRedisTemplate redis, TransactionTemplate transaction) {
        this.db = db;
        this.redis = redis;
        this.transaction = transaction;
    }

    @Scheduled(initialDelayString = "${outbox.poll-delay:PT1S}", fixedDelayString = "${outbox.poll-delay:PT1S}")
    public void sendPending() {
        int sent;
        do {
            sent = transaction.execute(tx -> sendBatch());
        } while (sent == BATCH_SIZE);
    }

    private int sendBatch() {
        // The row locks last until commit, so another copy of this service skips these events.
        List<PendingEvent> batch = db.sql("""
                        select id, event_id, type, payload from outbox
                        order by id limit ? for update skip locked""")
                .param(BATCH_SIZE)
                .query(PendingEvent.class)
                .list();
        int sent = 0;
        for (PendingEvent event : batch) {
            try {
                send(event);
            } catch (DataAccessException e) {
                log.warn("Could not send event {}, it stays in the outbox: {}", event.eventId(), e.toString());
                break;
            }
            db.sql("delete from outbox where id = ?").param(event.id()).update();
            sent++;
        }
        return sent;
    }

    private void send(PendingEvent event) {
        var fields = Map.of(Events.ID, event.eventId().toString(),
                Events.TYPE, event.type(), Events.PAYLOAD, event.payload());
        redis.opsForStream().add(StreamRecords.string(fields).withStreamKey(Events.STREAM), CAPPED);
    }
}
