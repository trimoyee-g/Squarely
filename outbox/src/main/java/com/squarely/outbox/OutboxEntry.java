package com.squarely.outbox;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One pending Kafka message, written in the same DB transaction as the business change that
 * caused it. The relay ({@link OutboxRelay}) publishes it after the transaction commits, then
 * deletes the row. {@code eventType} is the payload's class name so the relay can rebuild the
 * exact record and let {@code JsonSerializer} re-add the type headers consumers deserialize by.
 */
@Entity
@Table(name = "outbox")
public class OutboxEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String topic;

    @Column(name = "msg_key")
    private String msgKey;                 // Kafka partition key; nullable

    @Column(name = "event_type", nullable = false)
    private String eventType;              // fully-qualified class name of the payload

    @Column(nullable = false, columnDefinition = "text")
    private String payload;                // JSON

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(nullable = false)
    private int attempts = 0;              // failed publish tries, for the dead-letter cutoff

    @Column(name = "failed_at")
    private Instant failedAt;              // non-null once dead-lettered; such rows are skipped by the relay

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;              // why it last failed — the only clue an operator gets

    protected OutboxEntry() {}

    public OutboxEntry(String topic, String msgKey, String eventType, String payload) {
        this.topic = topic;
        this.msgKey = msgKey;
        this.eventType = eventType;
        this.payload = payload;
    }

    /** One more failed publish attempt; records the cause for later inspection. */
    void recordFailure(Throwable cause) {
        attempts++;
        lastError = cause.toString();
    }

    /** Park the row: keep it for inspection but stop the relay from retrying it or blocking behind it. */
    void deadLetter() {
        failedAt = Instant.now();
    }

    public Long getId() { return id; }
    public String getTopic() { return topic; }
    public String getMsgKey() { return msgKey; }
    public String getEventType() { return eventType; }
    public String getPayload() { return payload; }
    public Instant getCreatedAt() { return createdAt; }
    public int getAttempts() { return attempts; }
    public Instant getFailedAt() { return failedAt; }
    public String getLastError() { return lastError; }
}
