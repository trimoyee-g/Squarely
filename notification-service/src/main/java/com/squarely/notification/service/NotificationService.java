package com.squarely.notification.service;

import com.squarely.notification.domain.Notification;
import com.squarely.notification.repo.Repos.NotificationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class NotificationService {

    private final NotificationRepository repo;

    public NotificationService(NotificationRepository repo) {
        this.repo = repo;
    }

    @Transactional
    public void notify(String eventId, Long userId, String type, String message, String refType, Long refId) {
        repo.save(new Notification(eventId, userId, type, message, refType, refId));
    }

    @Transactional(readOnly = true)
    public List<NotificationView> list(long userId, boolean unreadOnly) {
        var rows = unreadOnly
                ? repo.findByUserIdAndReadFalseOrderByCreatedAtDesc(userId)
                : repo.findByUserIdOrderByCreatedAtDesc(userId);
        return rows.stream().map(NotificationService::view).toList();
    }

    @Transactional(readOnly = true)
    public long unreadCount(long userId) {
        return repo.countByUserIdAndReadFalse(userId);
    }

    @Transactional
    public void markRead(long userId, long notificationId) {
        repo.findById(notificationId)
                .filter(n -> n.getUserId() == userId)
                .ifPresent(n -> n.setRead(true));
    }

    public record NotificationView(long id, long userId, String type, String message,
                                   String refType, Long refId, boolean read,
                                   java.time.Instant createdAt) {}

    private static NotificationView view(Notification n) {
        return new NotificationView(n.getId(), n.getUserId(), n.getType(), n.getMessage(),
                n.getRefType(), n.getRefId(), n.isRead(), n.getCreatedAt());
    }
}
