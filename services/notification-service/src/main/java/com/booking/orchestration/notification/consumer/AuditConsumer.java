package com.booking.orchestration.notification.consumer;

import org.apache.avro.specific.SpecificRecordBase;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.service.AuditLog;

import lombok.RequiredArgsConstructor;

/**
 * Keeps every domain event as it happened: who and what changed, in an append-only table that is
 * queried when a booking has to be explained. Recording an event twice has no effect.
 */
@Component
@RequiredArgsConstructor
class AuditConsumer {

  private final AuditLog log;

  @KafkaListener(
      topics = {"booking-events", "payment-events", "inventory-events"},
      groupId = "audit-service")
  void onEvent(
      SpecificRecordBase event,
      @Header(KafkaHeaders.RECEIVED_KEY) String key,
      @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
    log.record(topic, key, event);
  }
}
