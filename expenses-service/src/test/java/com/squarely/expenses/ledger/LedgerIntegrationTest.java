package com.squarely.expenses.ledger;

import tools.jackson.databind.ObjectMapper;
import com.squarely.common.security.JwtService;
import com.squarely.expenses.events.OutboxRelay;
import com.squarely.expenses.group.domain.ExpenseGroup;
import com.squarely.expenses.group.domain.GroupMember;
import com.squarely.expenses.group.repo.Repos.GroupRepository;
import com.squarely.expenses.group.repo.Repos.MemberRepository;
import com.squarely.expenses.ledger.domain.LedgerEntry;
import com.squarely.expenses.ledger.domain.LedgerEntry.EntryType;
import com.squarely.expenses.ledger.repo.Repos.LedgerRepository;
import com.squarely.expenses.ledger.repo.Repos.SettlementRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Integration slice for ledger + settlements against real Postgres. The point of this
 * layer: prove the DB-enforced idempotency the mocked unit tests can only assume —
 * uq_settlement_idem (replayed key returns the same settlement). Redis is
 * unreachable throughout, so every settlement here also proves that never fails a payment.
 */
@SpringBootTest
@TestPropertySource(properties = {"spring.data.redis.port=1", "outbox.poll-delay=PT1H"})
@AutoConfigureMockMvc
@Testcontainers
class LedgerIntegrationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JwtService jwt;
    @Autowired GroupRepository groups;
    @Autowired MemberRepository members;
    @Autowired LedgerRepository ledger;
    @Autowired SettlementRepository settlements;
    @Autowired OutboxRelay relay;
    @Autowired JdbcTemplate db;

    private MockHttpServletRequestBuilder as(long userId, MockHttpServletRequestBuilder b) {
        return b.header("Authorization", "Bearer " + jwt.generateAccessToken(userId, "u" + userId + "@x.com"));
    }

    private String body(Object o) throws Exception { return json.writeValueAsString(o); }

    private long groupOf(long... userIds) {
        long groupId = groups.save(new ExpenseGroup(UUID.randomUUID().toString(), userIds[0])).getId();
        for (long id : userIds) members.save(new GroupMember(groupId, id, GroupMember.Role.MEMBER));
        return groupId;
    }

    private Map<String, Object> settlement(long groupId, long from, long to) {
        return Map.of("groupId", groupId, "fromUserId", from, "toUserId", to, "amount", "30.00");
    }

    @Test
    void eventsWaitInTheOutboxWhileRedisIsDown() throws Exception {
        long groupId = groupOf(80L, 81L);
        String created = mvc.perform(as(80L, post("/settlements")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(settlement(groupId, 80L, 81L))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = json.readTree(created).get("id").asLong();
        mvc.perform(as(80L, post("/settlements/" + id + "/claim"))).andExpect(status().isOk());

        relay.sendPending();

        assertEquals(1, db.queryForObject("select count(*) from outbox where type = 'payment.claimed' "
                + "and (payload::jsonb ->> 'settlementId')::bigint = ?", Integer.class, id));
    }

    @Test
    void personalDebtRejectsSelfDebtAndAcceptsValid() throws Exception {
        mvc.perform(as(1L, post("/personal-debts")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("debtorId", 1, "creditorId", 1, "amount", "10.00"))))
                .andExpect(status().isBadRequest());
        mvc.perform(as(1L, post("/personal-debts")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("debtorId", 1, "creditorId", 2, "amount", "10.00"))))
                .andExpect(status().isCreated());
    }

    /** Browsers with an older copy of the frontend still send it. */
    @Test
    void currencyFromOlderClientsIsIgnored() throws Exception {
        mvc.perform(as(1L, post("/personal-debts")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("debtorId", 1, "creditorId", 2, "amount", "10.00", "currency", "INR"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.currency").doesNotExist());
    }

    @Test
    void settlementReplayWithSameIdempotencyKeyReturnsSameRow() throws Exception {
        var req = body(settlement(groupOf(1L, 2L), 1L, 2L));

        long first = json.readTree(mvc.perform(as(1L, post("/settlements"))
                        .header("Idempotency-Key", "idem-1").contentType(MediaType.APPLICATION_JSON).content(req))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();

        long replay = json.readTree(mvc.perform(as(1L, post("/settlements"))
                        .header("Idempotency-Key", "idem-1").contentType(MediaType.APPLICATION_JSON).content(req))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();

        assertEquals(first, replay);   // uq_settlement_idem -> replay, not a duplicate
    }

    /**
     * The 0%-duplicate claim, actually measured: N threads fire the identical request with the
     * same Idempotency-Key at once, so they all miss the check-first read and all race to INSERT.
     * uq_settlement_idem lets exactly one win; the losers must replay the winner's row, not 500
     * and not insert a second. Sequential replay (above) cannot catch this — only real threads can.
     */
    @Test
    void concurrentIdenticalCreatesProduceExactlyOneSettlement() throws Exception {
        long groupId = groupOf(1L, 2L);
        var req = body(Map.of("groupId", groupId, "fromUserId", 1, "toUserId", 2,
                "amount", "30.00"));

        int threads = 8;
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        var results = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                start.await();   // release them together, so the reads interleave before any insert
                var res = mvc.perform(as(1L, post("/settlements"))
                                .header("Idempotency-Key", "idem-race")
                                .contentType(MediaType.APPLICATION_JSON).content(req))
                        .andReturn().getResponse();
                results.add(res.getStatus() + ":" + res.getContentAsString());
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS));

        assertTrue(results.stream().allMatch(r -> r.startsWith("201:")), "not all creates succeeded: " + results);
        var ids = results.stream().map(r -> {
            try { return json.readTree(r.substring(4)).get("id").asLong(); }
            catch (Exception e) { throw new RuntimeException(e); }
        }).distinct().toList();

        assertEquals(1, ids.size(), "callers saw different settlements: " + results);
        assertEquals(1, settlements.findByGroupIdOrderByCreatedAtDesc(groupId).size(), "duplicate row in Postgres");
    }

    @Test
    void fullSettlementHandshakeSettlesAndWritesLedgerEntry() throws Exception {
        long groupId = groupOf(1L, 2L);
        var req = body(settlement(groupId, 1L, 2L));
        long id = json.readTree(mvc.perform(as(1L, post("/settlements"))
                        .header("Idempotency-Key", "idem-2").contentType(MediaType.APPLICATION_JSON).content(req))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();

        // payer claims
        mvc.perform(as(1L, post("/settlements/" + id + "/claim")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAYMENT_CLAIMED"));
        // receiver acknowledges -> SETTLED + settling ledger entry
        mvc.perform(as(2L, post("/settlements/" + id + "/acknowledge")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"));

        mvc.perform(as(1L, get("/ledger/group/" + groupId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.type=='SETTLEMENT')].length()").isNotEmpty());
    }

    @Test
    void claimByNonPayerIsForbidden() throws Exception {
        var req = body(settlement(groupOf(1L, 2L), 1L, 2L));
        long id = json.readTree(mvc.perform(as(1L, post("/settlements"))
                        .header("Idempotency-Key", "idem-3").contentType(MediaType.APPLICATION_JSON).content(req))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();
        // user 2 is the receiver, not the payer
        mvc.perform(as(2L, post("/settlements/" + id + "/claim")))
                .andExpect(status().isForbidden());
    }

    @Test
    void strangerCannotCreateADebtBetweenTwoOtherPeople() throws Exception {
        mvc.perform(as(3L, post("/personal-debts")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("debtorId", 1, "creditorId", 2, "amount", "10.00"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyTheCreditorCanReverseAnEntry() throws Exception {
        long id = json.readTree(mvc.perform(as(1L, post("/personal-debts")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("debtorId", 1, "creditorId", 2, "amount", "10.00"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();

        mvc.perform(as(3L, post("/ledger/" + id + "/reverse"))).andExpect(status().isForbidden());
        mvc.perform(as(1L, post("/ledger/" + id + "/reverse"))).andExpect(status().isForbidden());
        mvc.perform(as(2L, post("/ledger/" + id + "/reverse"))).andExpect(status().isCreated());
    }

    @Test
    void onlyThePayerCanCreateASettlement() throws Exception {
        var req = body(settlement(groupOf(1L, 2L), 1L, 2L));
        for (long notPayer : new long[] {2L, 3L}) {
            mvc.perform(as(notPayer, post("/settlements")).contentType(MediaType.APPLICATION_JSON).content(req))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void reusingSomeoneElsesIdempotencyKeyDoesNotLeakTheirSettlement() throws Exception {
        mvc.perform(as(1L, post("/settlements")).header("Idempotency-Key", "idem-owned-by-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("fromUserId", 1, "toUserId", 2, "amount", "30.00"))))
                .andExpect(status().isCreated());
        mvc.perform(as(3L, post("/settlements")).header("Idempotency-Key", "idem-owned-by-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(Map.of("fromUserId", 3, "toUserId", 2, "amount", "5.00"))))
                .andExpect(status().isConflict());
    }

    @Test
    void onlyMembersCanReadAGroupsBalancesAndLedger() throws Exception {
        long groupId = groupOf(1L, 2L);
        for (String path : new String[] {"/balances/group/", "/ledger/group/"}) {
            mvc.perform(as(1L, get(path + groupId))).andExpect(status().isOk());
            mvc.perform(as(3L, get(path + groupId))).andExpect(status().isForbidden());
        }
    }

    @Test
    void groupSettlementsAreLimitedToPeopleInTheGroup() throws Exception {
        long groupId = groupOf(1L, 2L);
        mvc.perform(as(3L, post("/settlements")).contentType(MediaType.APPLICATION_JSON)
                .content(body(settlement(groupId, 3L, 1L)))).andExpect(status().isForbidden());
        mvc.perform(as(1L, post("/settlements")).contentType(MediaType.APPLICATION_JSON)
                .content(body(settlement(groupId, 1L, 3L)))).andExpect(status().isForbidden());
    }

    @Test
    void debtsWithSomeoneWhoLeftTheGroupCanStillBeSettled() throws Exception {
        long groupId = groupOf(1L);
        ledger.save(new LedgerEntry(groupId, 1L, 4L, new BigDecimal("30.00"), EntryType.EXPENSE, "EXPENSE", 8801L));
        ledger.save(new LedgerEntry(groupId, 5L, 1L, new BigDecimal("30.00"), EntryType.EXPENSE, "EXPENSE", 8802L));

        mvc.perform(as(1L, post("/settlements")).contentType(MediaType.APPLICATION_JSON)
                .content(body(settlement(groupId, 1L, 4L)))).andExpect(status().isCreated());
        mvc.perform(as(5L, post("/settlements")).contentType(MediaType.APPLICATION_JSON)
                .content(body(settlement(groupId, 5L, 1L)))).andExpect(status().isCreated());
    }
}
