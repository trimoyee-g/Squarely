package com.squarely.expenses.recurring.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/** Fires the recurring tick daily. Kept thin — all logic lives in RecurringService. */
@Component
public class RecurringScheduler {

    private final RecurringService recurring;

    public RecurringScheduler(RecurringService recurring) {
        this.recurring = recurring;
    }

    @Scheduled(cron = "${recurring.tick-cron:0 0 6 * * *}")   // 06:00 daily
    public void dailyTick() {
        recurring.tick(LocalDate.now());
    }
}
