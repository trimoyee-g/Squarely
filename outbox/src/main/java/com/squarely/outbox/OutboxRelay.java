package com.squarely.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.TriggerContext;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * Polls the outbox and publishes pending rows to Kafka, deleting each once the broker acks it.
 * This is what makes delivery durable: a row survives a broker outage and is retried on the next
 * tick instead of being lost. Reconstructs the original event object so the producer's
 * {@code JsonSerializer} re-adds the type headers consumers deserialize by.
 *
 * At-least-once by design — a crash between the ack and the delete re-sends the row. That is
 * fine here: every consumer is already idempotent (unique ledger ref, idempotency keys), which is
 * what Kafka's own at-least-once delivery requires anyway.
 *
 * poll-based, stops at the first transient failure to preserve order; safe to run on multiple
 * replicas — each tick grabs its batch with {@code FOR UPDATE SKIP LOCKED} so replicas take disjoint
 * rows. A poison row (bad payload, or {@code max-attempts} send failures) is dead-lettered — parked
 * with {@code failed_at} set so it stops blocking the queue but survives for inspection/replay.
 * Remaining ceiling: sub-second latency — switch to Debezium CDC on this table. Not needed at
 * current scale.
 */
@Component
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    @Value("${outbox.poll-ms:1000}") private long minMs = 1000;        // poll fast while draining
    @Value("${outbox.poll-max-ms:30000}") private long maxMs = 30000;  // back off to this when idle
    @Value("${outbox.max-attempts:10}") int maxAttempts = 10;  // send tries before a row is dead-lettered

    private final OutboxRepository repo;
    private final KafkaTemplate<String, Object> kafka;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;

    /** Current interval; doubles when a tick finds no work (or stalls), resets to minMs on progress. */
    volatile long delay = minMs;

    public OutboxRelay(OutboxRepository repo, KafkaTemplate<String, Object> kafka, ObjectMapper mapper,
                       PlatformTransactionManager txManager) {
        this.repo = repo;
        this.kafka = kafka;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(txManager);
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        delay = minMs;  // @Value fields are injected by now
        registrar.addTriggerTask(this::flush, this::nextRun);
    }

    private Instant nextRun(TriggerContext ctx) {
        Instant last = ctx.lastCompletion();
        return (last != null ? last : Instant.now()).plusMillis(delay);
    }

    public void flush() {
        // One transaction spans the whole drain so the FOR UPDATE SKIP LOCKED row locks are held
        // until the deletes commit — that is what keeps concurrent replicas off the same rows.
        boolean worked = Boolean.TRUE.equals(tx.execute(status -> drainBatch()));
        // drained something → keep polling fast; found nothing → double the wait, capped at maxMs
        delay = worked ? minMs : Math.min(delay * 2, maxMs);
    }

    private boolean drainBatch() {
        boolean worked = false;
        for (OutboxEntry e : repo.lockPendingBatch()) {
            try {
                Object event = mapper.readValue(e.getPayload(), Class.forName(e.getEventType()));
                kafka.send(e.getTopic(), e.getMsgKey(), event).get(10, TimeUnit.SECONDS);
                repo.delete(e);
                worked = true;
            } catch (Exception ex) {
                e.recordFailure(ex);
                if (poison(ex) || e.getAttempts() >= maxAttempts) {
                    // Bad payload, or tried enough times: park it so it stops blocking the queue.
                    // Kept in the table (failed_at set) for an operator to inspect/replay, not deleted.
                    e.deadLetter();
                    log.error("outbox dead-lettered id={} topic={} after {} attempts: {}",
                            e.getId(), e.getTopic(), e.getAttempts(), ex.toString());
                    worked = true;   // queue advanced past the poison row → keep draining fast
                    continue;
                }
                // Transient (broker down): stop here so ordering holds. Rows already sent commit; the
                // incremented attempt persists; the next tick retries from this same row.
                log.warn("outbox flush stalled at id={} topic={}: {}", e.getId(), e.getTopic(), ex.toString());
                break;
            }
        }
        return worked;
    }

    /** Permanent failure — no retry will ever fix it, so dead-letter on the first hit. */
    private static boolean poison(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof JsonProcessingException || t instanceof ClassNotFoundException) return true;
        }
        return false;
    }
}
