package com.booking.orchestration.notification.consumer;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.events.EventTopics;
import com.booking.orchestration.events.NotificationRequested;
import com.booking.orchestration.notification.service.NotificationDispatcher;
import com.booking.orchestration.notification.service.NotificationService;

import lombok.RequiredArgsConstructor;

/**
 * Reads the saga's requests to tell a user how a booking ended. The request becomes notifications
 * in one transaction (idempotent by event id), and they are delivered after it commits. A record
 * that fails is retried by the container's error handler and then dead-lettered.
 */
@Component
@RequiredArgsConstructor
class BookingEventConsumer {

  private final NotificationService service;
  private final NotificationDispatcher dispatcher;

  @KafkaListener(topics = EventTopics.NOTIFICATION, groupId = "notification-service")
  void onEvent(NotificationRequested event) {
    // Delivery failures are the dispatcher's business and never fail the record
    service.accept(event).forEach(dispatcher::deliver);
  }
}
