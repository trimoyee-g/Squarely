package com.squarely.expenses.group;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.squarely.common.events.Topics;
import com.squarely.common.security.JwtService;
import com.squarely.expenses.group.client.UserDirectory;
import com.squarely.expenses.ledger.service.LedgerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * HTTP → service → JPA → Postgres slice for groups. Proves the real security filter,
 * the DB-enforced unique(group_id, user_id) member constraint, and that the expense
 * path actually publishes to Kafka (broker mocked — the wire is covered by e2e).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class GroupIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JwtService jwt;

    @MockBean KafkaTemplate<String, Object> kafka;

    // No auth-service in this slice: fake the directory with the convention username "u{id}".
    @MockBean UserDirectory users;
    @SpyBean LedgerService ledger;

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
        // Publishing now runs through the outbox: the expense commits with an outbox row, and the
        // OutboxRelay poll (a scheduled task) sends it shortly after — hence the awaited verify.
        when(kafka.send(anyString(), anyString(), any())).thenReturn(CompletableFuture.completedFuture(null));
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

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                verify(kafka).send(eq(Topics.EXPENSE_ADDED), eq(Long.toString(groupId)), any()));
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
