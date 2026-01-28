package com.booking.orchestration.notification.consumer;

import org.apache.avro.specific.SpecificRecordBase;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.service.EventStatistics;

import lombok.RequiredArgsConstructor;

/** Counts domain events and the money they carry, per day: the numbers behind the reports. */
@Component
@RequiredArgsConstructor
class AnalyticsConsumer {

  private final EventStatistics statistics;

  @KafkaListener(
      topics = {"booking-events", "payment-events", "inventory-events"},
      groupId = "analytics-service")
  void onEvent(SpecificRecordBase event) {
    statistics.count(event);
  }
}
