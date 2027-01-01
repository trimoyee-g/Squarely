package com.squarely.expenses.events;

import com.squarely.common.events.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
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
 * The consumer removes events it has handled. While the stream is full, new ones wait in the outbox.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 100;

    private final JdbcClient db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transaction;
    private final long maxStreamLength;

    record PendingEvent(long id, UUID eventId, String type, String payload) {}

    public OutboxRelay(JdbcClient db, StringRedisTemplate redis, TransactionTemplate transaction,
                       @Value("${outbox.max-stream-length:10000}") long maxStreamLength) {
        this.db = db;
        this.redis = redis;
        this.transaction = transaction;
        this.maxStreamLength = maxStreamLength;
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
        if (batch.isEmpty() || !streamHasRoom()) return 0;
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

    /** Checked once per batch, so the stream can go over the limit by up to a batch per copy of this service. */
    private boolean streamHasRoom() {
        try {
            long length = redis.opsForStream().size(Events.STREAM);
            if (length < maxStreamLength) return true;
            log.warn("Event stream is full ({} entries), new events wait in the outbox", length);
        } catch (DataAccessException e) {
            log.warn("Could not reach the event stream, events stay in the outbox: {}", e.toString());
        }
        return false;
    }

    private void send(PendingEvent event) {
        var fields = Map.of(Events.ID, event.eventId().toString(),
                Events.TYPE, event.type(), Events.PAYLOAD, event.payload());
        redis.opsForStream().add(StreamRecords.string(fields).withStreamKey(Events.STREAM));
    }
}
