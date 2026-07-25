package com.squarely.auth;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.squarely.auth", "com.squarely.common", "com.squarely.outbox"})
@EntityScan({"com.squarely.auth", "com.squarely.outbox"})
@EnableJpaRepositories({"com.squarely.auth", "com.squarely.outbox"})
@EnableScheduling   // drives OutboxRelay
public class AuthApplication {
    public static void main(String[] args) {
        SpringApplication.run(AuthApplication.class, args);
    }
}
