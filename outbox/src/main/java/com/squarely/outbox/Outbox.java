package com.squarely.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * Enqueues an event as part of the caller's transaction. Call this from inside the same
 * {@code @Transactional} business method that made the change: the outbox row commits atomically
 * with it, so there is no window where the change is durable but the event is not — and if the
 * transaction rolls back, the row is never written. {@link OutboxRelay} does the actual sending.
 */
@Component
public class Outbox {

    private final OutboxRepository repo;
    private final ObjectMapper mapper;

    public Outbox(OutboxRepository repo, ObjectMapper mapper) {
        this.repo = repo;
        this.mapper = mapper;
    }

    public void append(String topic, String key, Object event) {
        try {
            repo.save(new OutboxEntry(topic, key, event.getClass().getName(),
                    mapper.writeValueAsString(event)));
        } catch (JsonProcessingException e) {
            // Un-serializable payload — fail the whole transaction rather than commit a change
            // whose event can never be published.
            throw new IllegalArgumentException("Cannot serialize outbox event " + event.getClass(), e);
        }
    }
}
