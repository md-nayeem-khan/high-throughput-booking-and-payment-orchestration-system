package com.booking.orchestration.common.events;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import com.booking.orchestration.common.resilience.PlatformResilience;

import io.github.resilience4j.retry.Retry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends the outbox to Kafka in id order. It stops at the first failure so that order is kept; a
 * crash between the send and the mark sends an event twice, which consumers absorb by event id. A
 * send is tried up to 5 times, with growing and randomized pauses, before the relay gives up until
 * its next round. The producer is idempotent and waits for every in-sync replica.
 */
@Slf4j
public class EventOutboxRelay implements DisposableBean {

  private static final long SEND_TIMEOUT_SECONDS = 10;

  private final EventOutbox outbox;
  private final KafkaTemplate<String, Object> kafka;
  private final Retry retry;
  private final int batch;
  private final int retentionDays;
  private final Counter published;
  private final Counter failed;
  private final AtomicLong pending = new AtomicLong();

  public EventOutboxRelay(
      EventOutbox outbox,
      KafkaTemplate<String, Object> kafka,
      PlatformResilience resilience,
      MeterRegistry meters,
      EventProperties.Outbox settings) {
    this.outbox = outbox;
    this.kafka = kafka;
    this.retry = resilience.kafkaRetry();
    this.batch = settings.batch();
    this.retentionDays = settings.retentionDays();
    this.published = meters.counter("outbox.events", "outcome", "published");
    this.failed = meters.counter("outbox.events", "outcome", "failed");
    meters.gauge("outbox.pending", pending);
  }

  @Scheduled(fixedDelayString = "${platform.events.outbox.interval:PT0.5S}")
  public void relay() {
    try {
      for (var event : outbox.unpublished(batch)) {
        if (!send(event)) {
          break;
        }
      }
      pending.set(outbox.pendingCount());
    } catch (RuntimeException e) {
      // The database is unreachable: the next round starts again
      log.warn("The outbox could not be read: {}", e.toString());
    }
  }

  private boolean send(EventOutbox.Pending event) {
    try {
      var record = EventCodec.fromJson(event.type(), event.payload());
      Retry.decorateCheckedRunnable(
              retry,
              () ->
                  kafka
                      .send(event.topic(), event.key(), record)
                      .get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS))
          .run();
      outbox.markPublished(event.id());
      published.increment();
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Throwable e) {
      failed.increment();
      log.warn("Outbox event {} not published, will retry: {}", event.id(), e.toString());
      return false;
    }
  }

  /** Published events are only kept for diagnosis, so they are removed after a few days. */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT10M")
  public void purge() {
    try {
      var removed = outbox.purgePublished(retentionDays);
      if (removed > 0) {
        log.info("Removed {} published outbox events", removed);
      }
    } catch (RuntimeException e) {
      log.warn("The outbox could not be cleaned: {}", e.toString());
    }
  }

  @Override
  public void destroy() {
    kafka.destroy();
  }
}
