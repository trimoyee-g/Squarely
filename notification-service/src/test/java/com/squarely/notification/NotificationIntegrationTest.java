package com.squarely.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import com.squarely.common.security.JwtService;
import com.squarely.notification.domain.PaymentObligation.Status;
import com.squarely.notification.domain.RecurringRule;
import com.squarely.notification.domain.RecurringRule.Cadence;
import com.squarely.notification.events.EventHandler;
import com.squarely.notification.repo.Repos.NotificationRepository;
import com.squarely.notification.repo.Repos.ObligationRepository;
import com.squarely.notification.repo.Repos.RecurringRuleRepository;
import com.squarely.notification.service.RecurringService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration slice for notifications against real Postgres. Proves the DB-enforced
 * uq_obligation_rule_due idempotency (a re-run tick can't duplicate an obligation) and
 * the Redis stream → EventConsumer → EventHandler → DB path, including retries.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {"events.poll-delay=PT0.1S", "events.retry-after=200ms"})
class NotificationIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> redisServer =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired MockMvc mvc;
    @Autowired JwtService jwt;
    @Autowired RecurringService recurring;
    @Autowired ObligationRepository obligations;
    @Autowired RecurringRuleRepository rules;
    @Autowired NotificationRepository notifications;
    @Autowired ObjectMapper json;
    @Autowired StringRedisTemplate redis;
    @SpyBean EventHandler handler;

    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + jwt.generateAccessToken(userId, "u" + userId + "@x.com"));
    }

    /**
     * Re-running the tick for the same (rule, due) through the real service + Postgres
     * must not duplicate the obligation and must NOT throw. generateUpcoming's check-first
     * guard skips the existing row; uq_obligation_rule_due is the backstop.
     */
    @Test
    void reRunTickForSameDueDateIsIdempotent() {
        LocalDate today = LocalDate.now();
        RecurringRule rule = recurring.createRule(new RecurringRule(5L, 10L, "Rent", "housing",
                new BigDecimal("1000.00"), "INR", Cadence.MONTHLY, null, today, List.of(10L, 11L)));

        recurring.tick(today);   // generates the obligation for `today`, advances the rule

        // Force the same (rule, due) to be processed again.
        RecurringRule fresh = rules.findById(rule.getId()).orElseThrow();
        fresh.setNextDueDate(today);
        rules.save(fresh);

        assertDoesNotThrow(() -> recurring.tick(today));
        assertEquals(1, obligations.findByRecurringRuleIdInOrderByDueDateAsc(List.of(rule.getId())).size());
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
        long notifId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(list).get(0).get("id").asLong();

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
    void consumerRecoversWhenRedisLosesTheStream() throws Exception {
        publish(expense(1L, 64L));
        awaitNotifications(64L, 1);

        redis.delete(Events.STREAM);
        publish(expense(2L, 64L));

        awaitNotifications(64L, 2);
    }

    private static String ruleJson(String dateField, long debtorId, long creditorId) {
        return """
                {"description":"Rent","category":"RENT","amount":1000,"currency":"INR","cadence":"MONTHLY",
                 "%s":"%s","memberUserIds":[%d,%d]}""".formatted(dateField, LocalDate.now(), debtorId, creditorId);
    }

    @Test
    void ruleCannotBeCreatedBetweenTwoOtherPeople() throws Exception {
        mvc.perform(as(42L, post("/recurring")).contentType(MediaType.APPLICATION_JSON)
                        .content(ruleJson("firstDueDate", 40, 41)))
                .andExpect(status().isForbidden());
    }

    @Test
    void ruleCannotBeEditedIntoOneBetweenTwoOtherPeople() throws Exception {
        long id = recurring.createRule(new RecurringRule(null, 40L, "Rent", "RENT",
                new BigDecimal("1000.00"), "INR", Cadence.MONTHLY, null, LocalDate.now(), List.of(40L, 41L))).getId();

        mvc.perform(as(40L, patch("/recurring/" + id)).contentType(MediaType.APPLICATION_JSON)
                        .content(ruleJson("nextDueDate", 41, 42)))
                .andExpect(status().isForbidden());
        assertEquals(List.of(40L, 41L), List.copyOf(rules.findById(id).orElseThrow().getMemberUserIds()));
    }

    @Test
    void onlyAPartyToTheBillCanSettleIt() throws Exception {
        LocalDate today = LocalDate.now();
        RecurringRule rule = recurring.createRule(new RecurringRule(null, 50L, "Wi-Fi", "bills",
                new BigDecimal("500.00"), "INR", Cadence.MONTHLY, null, today, List.of(50L, 51L)));
        recurring.tick(today);
        long id = obligations.findByRecurringRuleIdInOrderByDueDateAsc(List.of(rule.getId())).get(0).getId();

        mvc.perform(as(52L, post("/obligations/" + id + "/settle"))).andExpect(status().isForbidden());
        assertEquals(Status.DUE, obligations.findById(id).orElseThrow().getStatus());

        mvc.perform(as(50L, post("/obligations/" + id + "/settle"))).andExpect(status().isNoContent());
        assertEquals(Status.SETTLED, obligations.findById(id).orElseThrow().getStatus());
    }
}
