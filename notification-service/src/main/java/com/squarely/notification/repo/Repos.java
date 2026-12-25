package com.squarely.notification.repo;

import com.squarely.notification.domain.Notification;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public final class Repos {
    private Repos() {}

    public interface NotificationRepository extends JpaRepository<Notification, Long> {
        List<Notification> findByUserIdOrderByCreatedAtDesc(Long userId);
        List<Notification> findByUserIdAndReadFalseOrderByCreatedAtDesc(Long userId);
        long countByUserIdAndReadFalse(Long userId);
        boolean existsByEventId(String eventId);
    }
}
