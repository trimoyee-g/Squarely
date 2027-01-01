package com.squarely.notification;

import tools.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import com.squarely.common.security.JwtService;
import com.squarely.notification.events.EventHandler;
import com.squarely.notification.repo.Repos.NotificationRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration slice for notifications against real Postgres and Redis. Proves the Redis stream → EventConsumer → EventHandler → DB path, including retries.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {"events.poll-delay=PT0.1S", "events.retry-after=200ms"})
class NotificationIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> redisServer =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired MockMvc mvc;
    @Autowired JwtService jwt;
    @Autowired NotificationRepository notifications;
    @Autowired ObjectMapper json;
    @Autowired StringRedisTemplate redis;
    @MockitoSpyBean EventHandler handler;

    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + jwt.generateAccessToken(userId, "u" + userId + "@x.com"));
    }

    @Test
    void consumedExpenseEventCreatesNotificationPerParticipant() throws Exception {
        publish(expense(4242L, 20L, 21L));
        awaitNotifications(20L, 1);
        awaitNotifications(21L, 1);

        mvc.perform(as(20L, get("/notifications")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].type").value("EXPENSE_ADDED"))
                .andExpect(jsonPath("$[0].refId").value(4242));
    }

    @Test
    void markReadClearsUnreadCount() throws Exception {
        publish(expense(5555L, 30L));
        awaitNotifications(30L, 1);

        String list = mvc.perform(as(30L, get("/notifications")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long notifId = new tools.jackson.databind.ObjectMapper().readTree(list).get(0).get("id").asLong();

        mvc.perform(as(30L, post("/notifications/" + notifId + "/read")))
                .andExpect(status().isNoContent());
        mvc.perform(as(30L, get("/notifications/unread-count")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(0));
    }

    private Events.ExpenseAdded expense(long id, long... userIds) {
        var splits = java.util.Arrays.stream(userIds).boxed()
                .collect(java.util.stream.Collectors.toMap(u -> u, u -> new BigDecimal("10.00")));
        return new Events.ExpenseAdded(id, 5L, "Pizza", "food", new BigDecimal("20.00"), "INR",
                userIds[0], splits, Instant.now());
    }

    private String publish(Events.ExpenseAdded event) throws Exception {
        return publish(Events.EXPENSE_ADDED, json.writeValueAsString(event));
    }

    private String publish(String type, String payload) {
        return redis.opsForStream().add(Events.STREAM, Map.of(Events.TYPE, type, Events.PAYLOAD, payload)).getValue();
    }

    private void awaitNotifications(long userId, int count) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(count, notifications.findByUserIdOrderByCreatedAtDesc(userId).size()));
    }

    private void awaitNothingPending() {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(0, redis.opsForStream().pending(Events.STREAM, "notification-service").getTotalPendingMessages()));
    }

    @Test
    void redeliveredEventDoesNotNotifyTwice() throws Exception {
        String payload = json.writeValueAsString(expense(1L, 60L, 61L));

        handler.handle("60-0", Events.EXPENSE_ADDED, payload);
        handler.handle("60-0", Events.EXPENSE_ADDED, payload);

        awaitNotifications(60L, 1);
        awaitNotifications(61L, 1);
    }

    @Test
    void eventSentTwiceToTheStreamNotifiesOnce() throws Exception {
        var entry = Map.of(Events.ID, "event-65", Events.TYPE, Events.EXPENSE_ADDED,
                Events.PAYLOAD, json.writeValueAsString(expense(1L, 65L)));
        redis.opsForStream().add(Events.STREAM, entry);
        redis.opsForStream().add(Events.STREAM, entry);
        publish(expense(2L, 66L));

        awaitNotifications(66L, 1);   // the last entry is handled, so both copies were too
        awaitNotifications(65L, 1);
        verify(handler, times(2)).handle(eq("event-65"), anyString(), anyString());
    }

    @Test
    void failedEventIsRetriedUntilItSucceeds() throws Exception {
        String payload = json.writeValueAsString(expense(1L, 62L));
        doThrow(new IllegalStateException("database is down")).doCallRealMethod()
                .when(handler).handle(anyString(), anyString(), eq(payload));

        publish(Events.EXPENSE_ADDED, payload);

        awaitNotifications(62L, 1);
        verify(handler, times(2)).handle(anyString(), anyString(), eq(payload));
        awaitNothingPending();
    }

    @Test
    void brokenEventIsDroppedAfterFiveAttemptsWithoutBlockingOthers() throws Exception {
        String broken = publish(Events.EXPENSE_ADDED, "not json");
        publish(expense(1L, 63L));

        awaitNotifications(63L, 1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                verify(handler, times(5)).handle(eq(broken), anyString(), anyString()));
        awaitNothingPending();
        verify(handler, times(5)).handle(eq(broken), anyString(), anyString());
    }

    @Test
    void handledEventsAreRemovedFromTheStream() throws Exception {
        for (int i = 0; i < 5; i++) publish(expense(i, 67L));

        awaitNotifications(67L, 5);
        // The last one read stays as the marker for the next cleanup.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertEquals(1, redis.opsForStream().size(Events.STREAM)));
    }

    @Test
    void consumerRecoversWhenRedisLosesTheStream() throws Exception {
        publish(expense(1L, 64L));
        awaitNotifications(64L, 1);

        redis.delete(Events.STREAM);
        publish(expense(2L, 64L));

        awaitNotifications(64L, 2);
    }
}
