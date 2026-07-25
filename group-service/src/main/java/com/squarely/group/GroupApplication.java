package com.squarely.group;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.squarely.group", "com.squarely.common", "com.squarely.outbox"})
@EntityScan({"com.squarely.group", "com.squarely.outbox"})
@EnableJpaRepositories(basePackages = {"com.squarely.group", "com.squarely.outbox"},
        considerNestedRepositories = true)   // group repos are nested in Repos.java
@EnableFeignClients                          // AuthClient → auth-service
@EnableScheduling                            // drives OutboxRelay
public class GroupApplication {
    public static void main(String[] args) {
        SpringApplication.run(GroupApplication.class, args);
    }
}
