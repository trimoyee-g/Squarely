package com.squarely.ledger.kafka;

import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.Map;

/**
 * Retry-then-dead-letter for the consumers. Boot picks this
 * {@link DefaultErrorHandler} up as the
 * container's error handler automatically.
 *
 * Without it, a record this service cannot process (bad payload, or a DB error
 * that outlives
 * the retries) is retried, logged, and its offset committed — the expense is
 * gone, silently, and
 * the balance is wrong forever. With it, the record lands on
 * {@code <topic>.DLT} where it can be
 * inspected and replayed.
 *
 * nothing consumes the DLT currently. It is a durable parking lot, not a
 * workflow — replay is
 * a console-consumer away. Build automatic replay when someone is actually on
 * the hook to do it.
 */
@Configuration
public class KafkaErrorConfig {

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaProperties properties) {
        // Payloads that failed deserialization arrive here as raw byte[]; everything
        // else is a
        // real event object. One serializer that handles both, so the DLT record keeps
        // the
        // original bytes instead of throwing a second time on the way out.
        Serializer<Object> serializer = new DelegatingByTypeSerializer(Map.of(
                byte[].class, new ByteArraySerializer(),
                Object.class, new JsonSerializer<>()));

        var producerFactory = new DefaultKafkaProducerFactory<>(
                properties.buildProducerProperties(null), serializer, serializer);
        var recoverer = new DeadLetterPublishingRecoverer(new KafkaTemplate<>(producerFactory));

        // Exponential backoff so a DB outage that outlives a couple of retries doesn't
        // dead-letter a valid expense: 1s, 2s, 4s, 8s, 16s, 30s, 30s... capped, giving up
        // after ~90s total. A genuine poison message still fails every attempt and lands
        // on the DLT; a transient DB blip now retries to success instead of losing the row.
        var backOff = new ExponentialBackOff(1_000L, 2.0);
        backOff.setMaxInterval(30_000L);
        backOff.setMaxElapsedTime(90_000L);
        return new DefaultErrorHandler(recoverer, backOff);
    }
}
