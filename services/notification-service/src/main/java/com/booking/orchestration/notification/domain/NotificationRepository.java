package com.booking.orchestration.notification.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

  List<Notification> findByUserIdOrderByCreatedAtDesc(String userId, Pageable page);

  List<Notification> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);

  List<Notification> findByStatusAndCreatedAtBeforeOrderByCreatedAt(
      NotificationStatus status, Instant before, Pageable page);

  List<Notification> findByEventId(UUID eventId);
}
