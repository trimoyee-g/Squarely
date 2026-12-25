package com.squarely.expenses.group.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import feign.RequestInterceptor;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

/** Calls auth-service's internal user endpoints to translate between userId and username. */
@FeignClient(name = "auth-service", path = "/auth/internal/users", configuration = AuthClient.Config.class)
public interface AuthClient {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record UserView(long id, String username) {}

    @GetMapping
    List<UserView> byIds(@RequestParam("ids") List<Long> ids);

    @GetMapping("/by-username")
    List<UserView> byUsernames(@RequestParam("usernames") List<String> usernames);

    /** Forwards the caller's Bearer token — the internal endpoints require authentication. */
    class Config {
        @Bean
        RequestInterceptor forwardAuthHeader() {
            return template -> {
                var attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
                if (attrs != null) {
                    String header = attrs.getRequest().getHeader("Authorization");
                    if (header != null) template.header("Authorization", header);
                }
            };
        }
    }
}
