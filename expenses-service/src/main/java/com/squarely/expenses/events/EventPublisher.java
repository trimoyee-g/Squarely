package com.squarely.expenses.events;

import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Saves an event in the caller's transaction, so both commit or neither does. {@link OutboxRelay} sends it. */
@Component
public class EventPublisher {

    private final JdbcClient db;
    private final ObjectMapper json;

    public EventPublisher(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishAfterCommit(String type, Object event) {
        db.sql("insert into outbox (type, payload) values (?, ?)")
                .params(type, json.writeValueAsString(event))
                .update();
    }
}
