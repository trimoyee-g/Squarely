package com.squarely.notification.events;

import com.squarely.common.events.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands.TrimOptions;
import org.springframework.data.redis.connection.RedisStreamCommands.XTrimOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class EventConsumer {

    private static final Logger log = LoggerFactory.getLogger(EventConsumer.class);
    private static final String GROUP = "notification-service";
    private static final Consumer CONSUMER = Consumer.from(GROUP, GROUP);
    private static final int BATCH_SIZE = 100;
    private static final int MAX_ATTEMPTS = 5;

    private final StreamOperations<String, String, String> stream;
    private final EventHandler handler;
    private final Duration retryAfter;
    private boolean groupReady;

    public EventConsumer(StringRedisTemplate redis, EventHandler handler,
                         @Value("${events.retry-after:30s}") Duration retryAfter) {
        this.stream = redis.opsForStream();
        this.handler = handler;
        this.retryAfter = retryAfter;
    }

    @Scheduled(fixedDelayString = "${events.poll-delay:PT1S}")
    public void poll() {
        try {
            if (!groupReady) {
                createGroup();
                groupReady = true;
            }
            retryFailed();
            readNew();
            removeHandled();
        } catch (RuntimeException e) {
            groupReady = false;
            log.warn("Could not read events, retrying: {}", NestedExceptionUtils.getMostSpecificCause(e).toString());
        }
    }

    private void createGroup() {
        try {
            stream.createGroup(Events.STREAM, ReadOffset.from("0"), GROUP);
        } catch (RedisSystemException e) {
            if (!String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage()).contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    private void readNew() {
        List<MapRecord<String, String, String>> batch;
        do {
            batch = stream.read(CONSUMER, StreamReadOptions.empty().count(BATCH_SIZE),
                    StreamOffset.create(Events.STREAM, ReadOffset.lastConsumed()));
            batch.forEach(this::process);
        } while (batch.size() == BATCH_SIZE);
    }

    private void retryFailed() {
        for (PendingMessage failed : stream.pending(Events.STREAM, GROUP, Range.unbounded(), BATCH_SIZE)) {
            if (failed.getElapsedTimeSinceLastDelivery().compareTo(retryAfter) < 0) continue;
            if (failed.getTotalDeliveryCount() >= MAX_ATTEMPTS) {
                log.error("Giving up on event {} after {} attempts", failed.getId(), failed.getTotalDeliveryCount());
                stream.acknowledge(Events.STREAM, GROUP, failed.getId());
            } else {
                stream.claim(Events.STREAM, GROUP, GROUP, retryAfter, failed.getId()).forEach(this::process);
            }
        }
    }

    /**
     * Makes room for new events: the relay stops sending while the stream is full. Keeps everything
     * from the oldest event still being retried, or if there is none, from the last one read.
     * This is the stream's only consumer group. A second one would need its own position respected here.
     */
    private void removeHandled() {
        // Read before the pending list, so an event delivered in between is never removed.
        RecordId lastRead = stream.groups(Events.STREAM).stream()
                .filter(group -> group.groupName().equals(GROUP))
                .map(group -> RecordId.of(group.lastDeliveredId()))
                .findFirst().orElseThrow();
        PendingMessages oldest = stream.pending(Events.STREAM, GROUP, Range.unbounded(), 1);
        RecordId keepFrom = oldest.isEmpty() ? lastRead : oldest.get(0).getId();
        stream.trim(Events.STREAM, XTrimOptions.trim(TrimOptions.minId(keepFrom).exact()));
    }

    private void process(MapRecord<String, String, String> event) {
        var fields = event.getValue();
        // Entries sent before events had their own ID fall back to the stream entry's.
        String eventId = fields.getOrDefault(Events.ID, event.getId().getValue());
        try {
            handler.handle(eventId, fields.get(Events.TYPE), fields.get(Events.PAYLOAD));
        } catch (Exception e) {
            log.warn("Event {} failed, will retry", event.getId(), e);
            return;
        }
        stream.acknowledge(Events.STREAM, GROUP, event.getId());
    }
}
