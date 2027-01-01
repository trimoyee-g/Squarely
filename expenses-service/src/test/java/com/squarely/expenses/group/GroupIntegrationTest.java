package com.squarely.expenses.group;

import tools.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import com.squarely.common.security.JwtService;
import com.squarely.expenses.events.EventPublisher;
import com.squarely.expenses.events.OutboxRelay;
import com.squarely.expenses.group.client.UserDirectory;
import com.squarely.expenses.ledger.service.LedgerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * HTTP → service → JPA → Postgres slice for groups. Proves the real security filter,
 * the DB-enforced unique(group_id, user_id) member constraint, and that the expense
 * path actually publishes to the Redis stream.
 */
@SpringBootTest
@TestPropertySource(properties = {"outbox.poll-delay=PT1H",   // tests run the relay themselves
        "outbox.max-stream-length=300"})
@AutoConfigureMockMvc
@Testcontainers
class GroupIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> redisServer =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JwtService jwt;

    @Autowired StringRedisTemplate redis;
    @Autowired EventPublisher events;
    @Autowired OutboxRelay relay;
    @Autowired TransactionTemplate transaction;

    // No auth-service in this slice: fake the directory with the convention username "u{id}".
    @MockitoBean UserDirectory users;
    @MockitoSpyBean LedgerService ledger;

    @BeforeEach
    void startWithNoEvents() {
        relay.sendPending();
        redis.delete(Events.STREAM);
    }

    @BeforeEach
    void stubDirectory() {
        when(users.idForUsername(anyString()))
                .thenAnswer(inv -> Long.parseLong(inv.getArgument(0).toString().substring(1)));
    }

    /** A request authenticated as the given user id. */
    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + jwt.generateAccessToken(userId, "u" + userId + "@x.com"));
    }

    private String body(Object o) throws Exception { return json.writeValueAsString(o); }

    private long createGroupAs(long userId, String name) throws Exception {
        String res = mvc.perform(as(userId, post("/groups")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("name", name))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(res).get("id").asLong();
    }

    @Test
    void endpointsRequireAuthentication() throws Exception {
        mvc.perform(get("/groups")).andExpect(status().isUnauthorized());
    }

    @Test
    void createGroupMakesCreatorTheSoleOwnerMember() throws Exception {
        long groupId = createGroupAs(1L, "Flatmates");
        mvc.perform(as(1L, get("/groups/" + groupId + "/members")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].role").value("OWNER"));
    }

    @Test
    void duplicateMemberIsRejectedByDbConstraint() throws Exception {
        long groupId = createGroupAs(1L, "Trip");
        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "u2", "role", "MEMBER"))))
                .andExpect(status().isCreated());
        // second add of the same user -> unique(group_id,user_id) -> 409
        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "u2", "role", "MEMBER"))))
                .andExpect(status().isConflict());
    }

    @Test
    void addExpensePersistsSplitsAndPublishesEvent() throws Exception {
        long groupId = createGroupAs(1L, "Dinner");
        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "u2", "role", "MEMBER"))))
                .andExpect(status().isCreated());

        var expense = Map.of("description", "Pizza", "category", "food", "amount", "10.00",
                "currency", "inr", "paidBy", 1, "splitType", "EQUAL",
                "participants", Map.of(1, 0, 2, 0));
        mvc.perform(as(1L, post("/groups/" + groupId + "/expenses")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(expense)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.paidBy").value(1))
                .andExpect(jsonPath("$.splits.1").value(5.00))
                .andExpect(jsonPath("$.splits.2").value(5.00));

        relay.sendPending();
        var published = streamed();
        assertEquals(1, published.size());
        assertEquals(Events.EXPENSE_ADDED, published.get(0).get(Events.TYPE));
        var event = json.readValue(published.get(0).get(Events.PAYLOAD), Events.ExpenseAdded.class);
        assertEquals(groupId, event.groupId());
        assertEquals(java.util.Set.of(1L, 2L), event.splits().keySet());
    }

    private List<Map<String, String>> streamed() {
        return redis.<String, String>opsForStream().range(Events.STREAM, Range.unbounded())
                .stream().map(r -> r.getValue()).toList();
    }

    @Test
    void eventIsPublishedOnlyOnceTheTransactionCommits() {
        transaction.executeWithoutResult(tx -> {
            events.publishAfterCommit("rolled.back", Map.of());
            tx.setRollbackOnly();
        });
        relay.sendPending();
        assertEquals(List.of(), streamed());

        transaction.executeWithoutResult(tx -> {
            events.publishAfterCommit("committed", Map.of());
            CompletableFuture.runAsync(relay::sendPending).join();
            assertEquals(List.of(), streamed());
        });
        relay.sendPending();
        relay.sendPending();
        assertEquals(List.of("committed"), streamed().stream().map(e -> e.get(Events.TYPE)).toList());
    }

    @Test
    void eventSentAgainAfterACrashKeepsItsId() {
        transaction.executeWithoutResult(tx -> events.publishAfterCommit("crashed", Map.of()));

        // Redis has the event, but the delete never commits: the same state a crash leaves behind.
        transaction.executeWithoutResult(tx -> {
            relay.sendPending();
            tx.setRollbackOnly();
        });
        relay.sendPending();

        var published = streamed();
        assertEquals(2, published.size());
        assertNotNull(published.get(0).get(Events.ID));
        assertEquals(published.get(0), published.get(1));
    }

    @Test
    void twoRelaysDoNotSendTheSameEvent() {
        transaction.executeWithoutResult(tx -> events.publishAfterCommit("shared", Map.of()));

        transaction.executeWithoutResult(tx -> {
            relay.sendPending();
            CompletableFuture.runAsync(relay::sendPending).join();
        });

        assertEquals(1, streamed().size());
    }

    @Test
    void aBacklogLargerThanOneBatchIsSentInOrder() {
        transaction.executeWithoutResult(tx -> {
            for (int i = 0; i < 250; i++) events.publishAfterCommit("event-" + i, Map.of());
        });

        relay.sendPending();

        assertEquals(IntStream.range(0, 250).mapToObj(i -> "event-" + i).toList(),
                streamed().stream().map(e -> e.get(Events.TYPE)).toList());
    }

    @Test
    void eventsWaitInTheOutboxWhileTheStreamIsFull() {
        transaction.executeWithoutResult(tx -> {
            for (int i = 0; i < 450; i++) events.publishAfterCommit("event-" + i, Map.of());
        });

        relay.sendPending();
        relay.sendPending();
        assertEquals(IntStream.range(0, 300).mapToObj(i -> "event-" + i).toList(),
                streamed().stream().map(e -> e.get(Events.TYPE)).toList());

        redis.delete(Events.STREAM);   // the consumer catches up
        relay.sendPending();
        assertEquals(IntStream.range(300, 450).mapToObj(i -> "event-" + i).toList(),
                streamed().stream().map(e -> e.get(Events.TYPE)).toList());
    }

    @Test
    void expenseWithNonMemberParticipantIsForbidden() throws Exception {
        long groupId = createGroupAs(1L, "Solo");
        var expense = Map.of("description", "X", "category", "food", "amount", "10.00",
                "currency", "inr", "paidBy", 1, "splitType", "EQUAL",
                "participants", Map.of(1, 0, 99, 0));   // 99 is not a member
        mvc.perform(as(1L, post("/groups/" + groupId + "/expenses")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(expense)))
                .andExpect(status().isForbidden());
    }

    private long groupOfTwo(String name) throws Exception {
        long groupId = createGroupAs(1L, name);
        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "u2", "role", "MEMBER"))))
                .andExpect(status().isCreated());
        return groupId;
    }

    private MockHttpServletRequestBuilder addTenRupeePizza(long groupId) throws Exception {
        return as(1L, post("/groups/" + groupId + "/expenses")).contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("description", "Pizza", "category", "food", "amount", "10.00",
                        "currency", "inr", "paidBy", 1, "splitType", "EQUAL",
                        "participants", Map.of(1, 0, 2, 0))));
    }

    @Test
    void balancesIncludeAnExpenseAsSoonAsItIsAdded() throws Exception {
        long groupId = groupOfTwo("Instant balances");
        mvc.perform(addTenRupeePizza(groupId)).andExpect(status().isCreated());

        mvc.perform(as(2L, get("/balances/group/" + groupId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.net.1").value(5.00))
                .andExpect(jsonPath("$.net.2").value(-5.00));
    }

    @Test
    void expenseIsRolledBackWhenItsDebtsCannotBeRecorded() throws Exception {
        long groupId = groupOfTwo("Atomic");
        doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)).when(ledger).recordExpense(any());

        mvc.perform(addTenRupeePizza(groupId)).andExpect(status().isServiceUnavailable());

        mvc.perform(as(1L, get("/groups/" + groupId + "/expenses")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void addingAnUnknownUserIsRejectedWithoutTouchingTheGroup() throws Exception {
        long groupId = createGroupAs(1L, "Unknown user");
        doThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST)).when(users).idForUsername("ghost");

        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "ghost"))))
                .andExpect(status().isBadRequest());
        mvc.perform(as(1L, get("/groups/" + groupId + "/members")))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void memberLookupDoesNotHoldADatabaseConnection() throws Exception {
        long groupId = createGroupAs(1L, "No open transaction");
        when(users.idForUsername("u2")).thenAnswer(inv -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return 2L;
        });

        mvc.perform(as(1L, post("/groups/" + groupId + "/members")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("username", "u2"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(2));
    }
}
