package com.squarely.expenses.group.kafka;

import com.squarely.common.events.Events;
import com.squarely.common.events.Topics;
import com.squarely.expenses.group.repo.Repos.MemberRepository;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Keeps the denormalized group_members.username in sync when a user renames in auth-service. */
@Component
public class UserRenameConsumer {

    private final MemberRepository members;

    public UserRenameConsumer(MemberRepository members) {
        this.members = members;
    }

    @KafkaListener(topics = Topics.USER_RENAMED, groupId = "expenses-service")
    @Transactional
    public void onUserRenamed(Events.UserRenamed event) {
        members.renameUser(event.userId(), event.username());  // idempotent: sets to the given value
    }
}
