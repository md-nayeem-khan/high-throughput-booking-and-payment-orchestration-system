package com.booking.orchestration.notification.service;

import java.time.Clock;

import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.config.NotificationProperties;
import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationRepository;
import com.booking.orchestration.notification.domain.NotificationStatus;

import lombok.RequiredArgsConstructor;

/** Delivers notifications left PENDING by a crash between saving them and sending them. */
@Component
@RequiredArgsConstructor
public class PendingSweep {

  private static final int BATCH = 50;

  private final NotificationRepository notifications;
  private final NotificationDispatcher dispatcher;
  private final NotificationProperties properties;
  private final Clock clock;

  @Scheduled(fixedDelayString = "${notification.sweep-interval-ms:30000}")
  public int sweep() {
    var stale =
        notifications.findByStatusAndCreatedAtBeforeOrderByCreatedAt(
            NotificationStatus.PENDING,
            clock.instant().minus(properties.pendingGrace()),
            PageRequest.of(0, BATCH));
    stale.stream().map(Notification::getId).forEach(dispatcher::deliver);
    return stale.size();
  }
}
