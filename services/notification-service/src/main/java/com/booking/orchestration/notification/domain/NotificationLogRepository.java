package com.booking.orchestration.notification.domain;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationLogRepository extends JpaRepository<NotificationLog, Long> {

  List<NotificationLog> findByNotificationIdOrderByAttemptAsc(UUID notificationId);

  int countByNotificationId(UUID notificationId);
}
