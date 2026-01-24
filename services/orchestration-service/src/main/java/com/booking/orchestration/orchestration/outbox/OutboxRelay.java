package com.booking.orchestration.orchestration.outbox;

import java.util.concurrent.TimeUnit;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.resilience.PlatformResilience;

import io.github.resilience4j.retry.Retry;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends the outbox to Kafka in id order. It stops at the first failure so that order is kept; a
 * crash between the send and the mark sends an event twice, which consumers absorb by event id. A
 * send that fails is tried up to 5 times, with growing and randomized pauses, before the relay
 * gives up until its next round.
 */
@Slf4j
@Component
class OutboxRelay {

  private static final int BATCH = 100;

  private final Outbox outbox;
  private final KafkaTemplate<String, String> kafka;
  private final Retry retry;

  OutboxRelay(Outbox outbox, KafkaTemplate<String, String> kafka, PlatformResilience resilience) {
    this.outbox = outbox;
    this.kafka = kafka;
    this.retry = resilience.kafkaRetry();
  }

  @Scheduled(fixedDelayString = "${saga.outbox-interval-ms:500}")
  void relay() {
    for (var event : outbox.unpublished(BATCH)) {
      try {
        Retry.decorateCheckedRunnable(
                retry,
                () ->
                    kafka
                        .send(event.topic(), event.key(), event.payload())
                        .get(10, TimeUnit.SECONDS))
            .run();
        outbox.markPublished(event.id());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (Throwable e) {
        log.warn("Outbox event {} not published, will retry: {}", event.id(), e.toString());
        return;
      }
    }
  }
}
