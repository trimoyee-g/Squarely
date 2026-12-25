package com.squarely.expenses;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = {"com.squarely.expenses", "com.squarely.common", "com.squarely.outbox"})
@EntityScan({"com.squarely.expenses", "com.squarely.outbox"})
@EnableJpaRepositories(basePackages = {"com.squarely.expenses", "com.squarely.outbox"},
        considerNestedRepositories = true)
@EnableFeignClients
@EnableScheduling
public class ExpensesApplication {
    public static void main(String[] args) {
        SpringApplication.run(ExpensesApplication.class, args);
    }
}
