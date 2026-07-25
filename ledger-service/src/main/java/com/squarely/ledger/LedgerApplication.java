package com.squarely.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.squarely.ledger", "com.squarely.common", "com.squarely.outbox"})
@EntityScan({"com.squarely.ledger", "com.squarely.outbox"})
@EnableJpaRepositories(basePackages = {"com.squarely.ledger", "com.squarely.outbox"},
        considerNestedRepositories = true)   // ledger repos are nested in Repos.java
@EnableScheduling                            // drives OutboxRelay
public class LedgerApplication {
    public static void main(String[] args) {
        SpringApplication.run(LedgerApplication.class, args);
    }
}
