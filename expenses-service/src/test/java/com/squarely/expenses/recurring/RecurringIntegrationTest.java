package com.squarely.expenses.recurring;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.squarely.common.events.Events;
import com.squarely.common.security.JwtService;
import com.squarely.expenses.events.OutboxRelay;
import com.squarely.expenses.recurring.service.RecurringService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@TestPropertySource(properties = "outbox.poll-delay=PT1H")   // tests run the relay themselves
@AutoConfigureMockMvc
@Testcontainers
class RecurringIntegrationTest {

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
    @Autowired RecurringService recurring;
    @Autowired OutboxRelay relay;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate transaction;

    private final LocalDate today = LocalDate.now();

    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + jwt.generateAccessToken(userId, "u" + userId + "@x.com"));
    }

    private MockHttpServletRequestBuilder withBody(MockHttpServletRequestBuilder b, Object body) throws Exception {
        return b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mvc.perform(request).andExpect(status().is2xxSuccessful())
                .andReturn().getResponse().getContentAsString());
    }

    private Map<String, Object> rent(long debtorId, long creditorId) {
        return new HashMap<>(Map.of("debtorId", debtorId, "creditorId", creditorId, "description", "Rent",
                "category", "RENT", "amount", "1000.00", "currency", "inr", "cadence", "MONTHLY",
                "firstDueDate", today.toString(), "nextDueDate", today.toString()));
    }

    private long createRule(long debtorId, long creditorId) throws Exception {
        return read(as(creditorId, withBody(post("/recurring"), rent(debtorId, creditorId)))).get("id").asLong();
    }

    private JsonNode billsOf(long userId) throws Exception {
        return read(as(userId, get("/obligations")));
    }

    private long dueBill(long debtorId, long creditorId) throws Exception {
        createRule(debtorId, creditorId);
        recurring.tick(today);
        return billsOf(debtorId).get(0).get("id").asLong();
    }

    @Test
    void ruleBelongsToTheCallerAndIsVisibleToBothPeople() throws Exception {
        JsonNode rule = read(as(10L, withBody(post("/recurring"), rent(11L, 10L))));

        assertEquals(10L, rule.get("createdBy").asLong());
        assertEquals("INR", rule.get("currency").asString());
        for (long userId : new long[] {10L, 11L}) {
            mvc.perform(as(userId, get("/recurring"))).andExpect(jsonPath("$.length()").value(1))
                    .andExpect(jsonPath("$[0].debtorId").value(11))
                    .andExpect(jsonPath("$[0].creditorId").value(10));
        }
        mvc.perform(as(12L, get("/recurring"))).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void rulesThatCannotWorkAreRejected() throws Exception {
        mvc.perform(as(22L, withBody(post("/recurring"), rent(20L, 21L)))).andExpect(status().isForbidden());
        mvc.perform(as(20L, withBody(post("/recurring"), rent(20L, 20L)))).andExpect(status().isBadRequest());
        var custom = rent(20L, 21L);
        custom.put("cadence", "CUSTOM");
        mvc.perform(as(20L, withBody(post("/recurring"), custom))).andExpect(status().isBadRequest());
    }

    @Test
    void endpointsRequireAuthentication() throws Exception {
        mvc.perform(get("/recurring")).andExpect(status().isUnauthorized());
        mvc.perform(post("/obligations/1/settle")).andExpect(status().isUnauthorized());
    }

    @Test
    void runningTheJobTwiceDoesNotDuplicateBillsOrReminders() throws Exception {
        createRule(30L, 31L);
        mvc.perform(as(30L, post("/recurring/run"))).andExpect(status().isNoContent());
        db.update("update recurring_rules set next_due_date = ? where debtor_id = 30", today);
        mvc.perform(as(30L, post("/recurring/run"))).andExpect(status().isNoContent());

        assertEquals(1, billsOf(30L).size());
        assertEquals(List.of("DUE"), remindersFor(30L));
    }

    private List<String> remindersFor(long debtorId) throws Exception {
        relay.sendPending();
        List<String> statuses = new ArrayList<>();
        for (var entry : redis.<String, String>opsForStream().range(Events.STREAM, Range.unbounded())) {
            if (!Events.BILL_REMINDER.equals(entry.getValue().get(Events.TYPE))) continue;
            var reminder = json.readValue(entry.getValue().get(Events.PAYLOAD), Events.BillReminder.class);
            if (reminder.debtorId() == debtorId) statuses.add(reminder.status());
        }
        return statuses;
    }

    @Test
    void aBillIsAnnouncedAheadAndAgainOnTheDay() throws Exception {
        var later = rent(35L, 36L);
        later.put("firstDueDate", today.plusDays(3).toString());
        read(as(35L, withBody(post("/recurring"), later)));

        recurring.tick(today);
        assertEquals(List.of("UPCOMING"), remindersFor(35L));

        recurring.tick(today.plusDays(3));
        assertEquals(List.of("UPCOMING", "DUE"), remindersFor(35L));
    }

    @Test
    void jobIsSkippedWhileAnotherCopyRunsIt() throws Exception {
        createRule(40L, 41L);
        transaction.executeWithoutResult(tx -> {
            db.queryForObject("select pg_try_advisory_xact_lock(hashtext('recurring-tick'))", Boolean.class);
            CompletableFuture.runAsync(() -> recurring.tick(today)).join();
        });
        assertEquals(0, billsOf(40L).size());

        recurring.tick(today);
        assertEquals(1, billsOf(40L).size());
    }

    @Test
    void onlyThePersonWhoOwesTheBillCanSettleIt() throws Exception {
        long bill = dueBill(50L, 51L);
        for (long other : new long[] {51L, 52L}) {
            mvc.perform(as(other, post("/obligations/" + bill + "/settle"))).andExpect(status().isForbidden());
        }
        assertEquals("DUE", billsOf(50L).get(0).get("status").asString());

        JsonNode settlement = read(as(50L, post("/obligations/" + bill + "/settle")));

        assertEquals(50L, settlement.get("fromUserId").asLong());
        assertEquals(51L, settlement.get("toUserId").asLong());
        assertEquals("SETTLED", billsOf(50L).get(0).get("status").asString());
        assertEquals(settlement.get("id").asLong(), billsOf(50L).get(0).get("settlementId").asLong());
    }

    @Test
    void payingABillLeavesBothPeopleEven() throws Exception {
        long bill = dueBill(60L, 61L);
        long settlement = read(as(60L, post("/obligations/" + bill + "/settle"))).get("id").asLong();
        mvc.perform(as(60L, get("/balances/me"))).andExpect(jsonPath("$.totalOwed").value(1000.00));

        read(as(60L, post("/settlements/" + settlement + "/claim")));
        read(as(61L, post("/settlements/" + settlement + "/acknowledge")));

        for (long userId : new long[] {60L, 61L}) {
            mvc.perform(as(userId, get("/balances/me"))).andExpect(jsonPath("$.breakdown.length()").value(0));
        }
    }

    @Test
    void settlingTheSameBillAtOnceCreatesOneSettlement() throws Exception {
        long bill = dueBill(70L, 71L);
        Callable<Long> settle = () -> read(as(70L, post("/obligations/" + bill + "/settle"))).get("id").asLong();

        var pool = Executors.newFixedThreadPool(8);
        var ids = new HashSet<Long>();
        for (var result : pool.invokeAll(java.util.Collections.nCopies(8, settle))) ids.add(result.get());
        pool.shutdown();

        assertEquals(1, ids.size());
        mvc.perform(as(70L, get("/settlements"))).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(as(70L, get("/balances/me"))).andExpect(jsonPath("$.totalOwed").value(1000.00));
    }

    @Test
    void jobDoesNotOverwriteABillThatIsBeingSettled() throws Exception {
        long bill = dueBill(80L, 81L);

        var tick = transaction.execute(tx -> {
            recurring.settle(bill, 80L);
            var running = CompletableFuture.runAsync(() -> recurring.tick(today.plusDays(1)));
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> running.get(1, java.util.concurrent.TimeUnit.SECONDS));
            return running;
        });
        tick.join();

        JsonNode settled = billsOf(80L).get(0);
        assertEquals("SETTLED", settled.get("status").asString());
        assertTrue(settled.get("settlementId").isNumber());
    }

    @Test
    void editingOrDeletingARuleDoesNotChangeExistingBills() throws Exception {
        long rule = createRule(90L, 91L);
        recurring.tick(today);

        read(as(91L, withBody(patch("/recurring/" + rule), rent(91L, 92L))));
        mvc.perform(as(91L, delete("/recurring/" + rule))).andExpect(status().isNoContent());

        JsonNode bill = billsOf(90L).get(0);
        assertEquals(90L, bill.get("debtorId").asLong());
        assertEquals(91L, bill.get("creditorId").asLong());
        assertEquals(0, billsOf(92L).size());
    }
}
