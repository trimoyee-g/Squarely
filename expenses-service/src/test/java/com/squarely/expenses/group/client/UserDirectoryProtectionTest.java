package com.squarely.expenses.group.client;

import com.squarely.expenses.group.client.AuthClient.UserView;
import feign.FeignException;
import feign.Request;
import feign.RequestTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/** The circuit breaker and bulkhead around auth-service. {@link UserDirectoryTest} covers the HTTP side. */
class UserDirectoryProtectionTest {

    private static final List<UserView> PRIYA = List.of(new UserView(7, "priya"));

    private final AuthClient auth = mock(AuthClient.class);

    private static FeignException answer(int status) {
        var request = Request.create(Request.HttpMethod.GET, "/", Map.of(), null, null, new RequestTemplate());
        return status < 500
                ? new FeignException.Unauthorized("rejected", request, null, null)
                : new FeignException.InternalServerError("broken", request, null, null);
    }

    private static int statusOf(UserDirectory users) {
        return assertThrows(ResponseStatusException.class, () -> users.idForUsername("priya"))
                .getStatusCode().value();
    }

    @Test
    void stopsCallingAuthAfterRepeatedFailures() {
        var users = new UserDirectory(auth, Duration.ofMinutes(1));
        when(auth.byUsernames(anyList())).thenThrow(answer(500));

        for (int i = 0; i < UserDirectory.CALLS_BEFORE_JUDGING + 10; i++) assertEquals(503, statusOf(users));

        verify(auth, times(UserDirectory.CALLS_BEFORE_JUDGING)).byUsernames(anyList());
    }

    @Test
    void callsAuthAgainOnceItRecovers() throws Exception {
        var users = new UserDirectory(auth, Duration.ofMillis(100));
        when(auth.byUsernames(anyList())).thenThrow(answer(500));
        for (int i = 0; i < UserDirectory.CALLS_BEFORE_JUDGING; i++) statusOf(users);

        doReturn(PRIYA).when(auth).byUsernames(anyList());
        Thread.sleep(200);

        for (int i = 0; i < 5; i++) assertEquals(7, users.idForUsername("priya"));
    }

    @Test
    void rejectedRequestsDoNotStopCallsForEveryoneElse() {
        var users = new UserDirectory(auth, Duration.ofMinutes(1));
        when(auth.byUsernames(anyList())).thenThrow(answer(401));
        for (int i = 0; i < 20; i++) assertEquals(401, statusOf(users));

        doReturn(PRIYA).when(auth).byUsernames(anyList());
        assertEquals(7, users.idForUsername("priya"));
    }

    @Test
    void turnsCallersAwayWhenTooManyAreAlreadyWaiting() throws Exception {
        var users = new UserDirectory(auth, Duration.ofMinutes(1));
        var waiting = new CountDownLatch(UserDirectory.MAX_CONCURRENT_CALLS);
        var release = new CountDownLatch(1);
        when(auth.byUsernames(anyList())).thenAnswer(call -> {
            waiting.countDown();
            release.await();
            return PRIYA;
        });

        try (var threads = Executors.newCachedThreadPool()) {
            List<Future<Long>> calls = IntStream.range(0, UserDirectory.MAX_CONCURRENT_CALLS)
                    .mapToObj(i -> threads.submit(() -> users.idForUsername("priya"))).toList();
            try {
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertEquals(503, statusOf(users)));
            } finally {
                release.countDown();
            }
            for (var call : calls) assertEquals(7, call.get(5, TimeUnit.SECONDS));
        }
        assertEquals(7, users.idForUsername("priya"));
    }
}
