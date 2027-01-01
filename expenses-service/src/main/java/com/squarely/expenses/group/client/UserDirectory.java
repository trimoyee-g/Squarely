package com.squarely.expenses.group.client;

import com.squarely.expenses.group.client.AuthClient.UserView;
import feign.FeignException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;

/**
 * Looks users up in auth-service without letting trouble there spread. After repeated failures the
 * circuit breaker stops calling it for a while, and the bulkhead caps how many request threads can
 * be waiting on it at once. Either way the caller gets a 503 straight away.
 */
@Component
public class UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(UserDirectory.class);
    static final int MAX_CONCURRENT_CALLS = 20;
    static final int CALLS_BEFORE_JUDGING = 5;

    private final AuthClient auth;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public UserDirectory(AuthClient auth, @Value("${auth-client.retry-after:10s}") Duration retryAfter) {
        this.auth = auth;
        this.breaker = CircuitBreaker.of("auth-service", CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(CALLS_BEFORE_JUDGING)
                .failureRateThreshold(50)
                .waitDurationInOpenState(retryAfter)
                .permittedNumberOfCallsInHalfOpenState(2)
                // A 4xx is about this caller's request. It means auth-service is up and answering.
                .recordException(e -> !(e instanceof FeignException.FeignClientException))
                .build());
        this.bulkhead = Bulkhead.of("auth-service", BulkheadConfig.custom()
                .maxConcurrentCalls(MAX_CONCURRENT_CALLS)
                .maxWaitDuration(Duration.ZERO)
                .build());
        breaker.getEventPublisher().onStateTransition(e ->
                log.warn("auth-service circuit breaker: {}", e.getStateTransition()));
    }

    public long idForUsername(String username) {
        return lookUp(username).stream()
                .filter(u -> u.username().equals(username))
                .map(UserView::id)
                .findFirst()
                .orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown username: " + username));
    }

    private List<UserView> lookUp(String username) {
        try {
            // Bulkhead outside, so a call it turns away doesn't count as an auth-service failure.
            return bulkhead.executeSupplier(() ->
                    breaker.executeSupplier(() -> auth.byUsernames(List.of(username))));
        } catch (FeignException.Unauthorized e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Your session is no longer valid, please sign in again", e);
        } catch (FeignException.Forbidden e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You are not allowed to look up users", e);
        } catch (FeignException | CallNotPermittedException | BulkheadFullException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not look up the user, please try again", e);
        }
    }
}
