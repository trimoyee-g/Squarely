package com.squarely.expenses.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;

@Component
public class EventPublisher {

    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);
    private static final XAddOptions CAPPED = XAddOptions.maxlen(10_000).approximateTrimming(true);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public EventPublisher(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public void publishAfterCommit(String type, Object event) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send(type, event);
            }
        });
    }

    private void send(String type, Object event) {
        try {
            var fields = Map.of(Events.TYPE, type, Events.PAYLOAD, json.writeValueAsString(event));
            var entry = StreamRecords.string(fields).withStreamKey(Events.STREAM);
            redis.execute((RedisCallback<RecordId>) c -> ((StringRedisConnection) c).xAdd(entry, CAPPED));
        } catch (JsonProcessingException | RuntimeException e) {
            log.error("Could not publish {}, its notification is lost", type, e);
        }
    }
}
