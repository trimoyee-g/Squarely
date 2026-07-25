package com.squarely.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxRelayTest {

    /** Stand-in event; the relay only needs a public type it can Class.forName + deserialize. */
    public record Ping(String msg, int n) {}

    @Mock OutboxRepository repo;
    @Mock KafkaTemplate<String, Object> kafka;
    @Mock PlatformTransactionManager txManager;   // TransactionTemplate just runs the callback inline

    final ObjectMapper mapper = new ObjectMapper();
    OutboxRelay relay;

    @BeforeEach
    void setUp() {
        relay = new OutboxRelay(repo, kafka, mapper, txManager);
    }

    private OutboxEntry rowFor(Ping p) throws Exception {
        return new OutboxEntry("topic.x", "k1", Ping.class.getName(), mapper.writeValueAsString(p));
    }

    @Test
    void publishesReconstructedEventThenDeletesRow() throws Exception {
        OutboxEntry row = rowFor(new Ping("hi", 7));
        when(repo.lockPendingBatch()).thenReturn(List.of(row));
        when(kafka.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));

        relay.flush();

        verify(kafka).send(eq("topic.x"), eq("k1"), eq(new Ping("hi", 7)));  // exact round-trip
        verify(repo).delete(row);
    }

    @Test
    void backsOffWhenIdleAndResetsOnWork() throws Exception {
        when(repo.lockPendingBatch()).thenReturn(List.of());
        relay.flush();
        long afterOneIdle = relay.delay;      // 1000 -> 2000
        relay.flush();
        assert relay.delay == afterOneIdle * 2 : "idle ticks should double the interval";

        OutboxEntry row = rowFor(new Ping("hi", 7));
        when(repo.lockPendingBatch()).thenReturn(List.of(row));
        when(kafka.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
        relay.flush();
        assert relay.delay == 1000 : "progress should reset to minMs";
    }

    @Test
    void deadLettersPoisonRowInsteadOfBlocking() throws Exception {
        // Unresolvable event type → Class.forName throws → permanent, never even reaches Kafka.
        OutboxEntry poison = new OutboxEntry("topic.x", "k1", "com.squarely.Nope", "{}");
        when(repo.lockPendingBatch()).thenReturn(List.of(poison));

        relay.flush();

        verify(kafka, never()).send(anyString(), anyString(), any());
        verify(repo, never()).delete(any());              // parked, not deleted
        assert poison.getFailedAt() != null : "poison row should be dead-lettered";
        assert poison.getLastError() != null : "should record why it failed";
    }

    @Test
    void deadLettersMalformedPayload() {
        // Resolvable type but invalid JSON → mapper throws JsonProcessingException → permanent.
        OutboxEntry bad = new OutboxEntry("topic.x", "k1", Ping.class.getName(), "{not json");
        when(repo.lockPendingBatch()).thenReturn(List.of(bad));

        relay.flush();

        verify(kafka, never()).send(anyString(), anyString(), any());
        assert bad.getFailedAt() != null : "malformed payload should be dead-lettered";
    }

    @Test
    void deadLettersAfterMaxAttempts() throws Exception {
        relay.maxAttempts = 1;                     // next transient failure trips the cutoff
        OutboxEntry row = rowFor(new Ping("hi", 7));
        when(repo.lockPendingBatch()).thenReturn(List.of(row));
        when(kafka.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        relay.flush();

        verify(repo, never()).delete(any());       // parked, not deleted
        assert row.getFailedAt() != null : "row past max-attempts should be dead-lettered, not retried forever";
    }

    @Test
    void triggerSchedulesFromLastCompletionElseNow() {
        ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();
        relay.configureTasks(registrar);
        Trigger trigger = registrar.getTriggerTaskList().get(0).getTrigger();

        assert trigger.nextExecution(new SimpleTriggerContext()) != null;  // no prior run → relative to now

        Instant done = Instant.parse("2026-01-01T00:00:00Z");
        SimpleTriggerContext ctx = new SimpleTriggerContext();
        ctx.update(done, done, done);
        assert trigger.nextExecution(ctx).equals(done.plusMillis(relay.delay))
                : "should schedule delay after the last completion";
    }

    @Test
    void keepsRowAndStopsWhenBrokerFails() throws Exception {
        OutboxEntry row = rowFor(new Ping("hi", 7));
        when(repo.lockPendingBatch()).thenReturn(List.of(row));
        when(kafka.send(anyString(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        relay.flush();

        verify(repo, never()).delete(any());   // durable: unsent row survives for the next tick
    }
}
