package com.squarely.expenses.group.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = UserDirectoryTest.Slice.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class UserDirectoryTest {

    @Configuration
    @EnableFeignClients(clients = AuthClient.class)
    @ImportAutoConfiguration({FeignAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class})
    @Import(UserDirectory.class)
    static class Slice {}

    static final HttpServer auth = startAuth();

    @DynamicPropertySource
    static void pointAtFakeAuth(DynamicPropertyRegistry registry) {
        registry.add("AUTH_SERVICE_URL",
                () -> "http://localhost:" + auth.getAddress().getPort());
    }

    @AfterAll
    static void stopAuth() { auth.stop(0); }

    @Autowired UserDirectory users;

    private static HttpServer startAuth() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r);
                t.setDaemon(true);
                return t;
            }));
            server.createContext("/auth/internal/users/by-username", UserDirectoryTest::answer);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        if (query.endsWith("=slow")) {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] json = (query.endsWith("=priya") ? "[{\"id\":7,\"username\":\"priya\"}]" : "[]")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        int status = query.endsWith("=broken") ? 500
                : query.endsWith("=expired") ? 401
                : query.endsWith("=forbidden") ? 403
                : 200;
        exchange.sendResponseHeaders(status, json.length);
        exchange.getResponseBody().write(json);
        exchange.close();
    }

    private int statusOf(String username) {
        return assertThrows(ResponseStatusException.class, () -> users.idForUsername(username))
                .getStatusCode().value();
    }

    @Test
    void findsTheIdOfAKnownUser() {
        assertEquals(7L, users.idForUsername("priya"));
    }

    @Test
    void unknownUserIsABadRequest() {
        assertEquals(400, statusOf("ghost"));
    }

    @Test
    void brokenAuthServiceIsReportedAsUnavailable() {
        assertEquals(503, statusOf("broken"));
    }

    @Test
    void rejectedTokenIsReportedAsUnauthorized() {
        assertEquals(401, statusOf("expired"));
    }

    @Test
    void forbiddenLookupIsReportedAsForbidden() {
        assertEquals(403, statusOf("forbidden"));
    }

    @Test
    void slowAuthServiceGivesUpWithinAFewSeconds() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(503, statusOf("slow")));
    }
}
