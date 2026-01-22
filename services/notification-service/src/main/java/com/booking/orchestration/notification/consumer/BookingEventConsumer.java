package com.booking.orchestration.notification.consumer;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.service.NotificationDispatcher;
import com.booking.orchestration.notification.service.NotificationService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads BookingConfirmed, BookingCancelled and PaymentFailed. The event becomes notifications in
 * one transaction (idempotent by event id), and they are delivered after it commits. A message that
 * cannot be read is retried by the container's error handler and then dead-lettered.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class BookingEventConsumer {

  private final NotificationService service;
  private final NotificationDispatcher dispatcher;

  @KafkaListener(
      topics = {"booking-events", "payment-events"},
      groupId = "notification-service")
  void onEvent(String payload) {
    // Delivery failures are the dispatcher's business and never fail the message
    service.accept(payload).forEach(dispatcher::deliver);
  }
}
