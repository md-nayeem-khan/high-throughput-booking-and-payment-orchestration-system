package com.booking.orchestration.orchestration.outbox;

import java.util.concurrent.TimeUnit;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends the outbox to Kafka in id order. It stops at the first failure so that order is kept; a
 * crash between the send and the mark sends an event twice, which consumers absorb by event id.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class OutboxRelay {

  private static final int BATCH = 100;

  private final Outbox outbox;
  private final KafkaTemplate<String, String> kafka;

  @Scheduled(fixedDelayString = "${saga.outbox-interval-ms:500}")
  void relay() {
    for (var event : outbox.unpublished(BATCH)) {
      try {
        kafka.send(event.topic(), event.key(), event.payload()).get(10, TimeUnit.SECONDS);
        outbox.markPublished(event.id());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Exception e) {
        log.warn("Outbox event {} not published, will retry: {}", event.id(), e.toString());
        return;
      }
    }
  }
}
