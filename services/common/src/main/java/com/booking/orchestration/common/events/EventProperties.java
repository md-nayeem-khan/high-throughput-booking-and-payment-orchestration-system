package com.booking.orchestration.common.events;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings of the event plumbing: {@code platform.events.*}. */
@ConfigurationProperties("platform.events")
public record EventProperties(String schemaRegistryUrl, Outbox outbox, Consumer consumer) {

  public EventProperties {
    schemaRegistryUrl = schemaRegistryUrl == null ? "http://localhost:18081" : schemaRegistryUrl;
    outbox = outbox == null ? new Outbox(false, Duration.ofMillis(500), 100, 5) : outbox;
    consumer = consumer == null ? new Consumer(false, 4, Duration.ofSeconds(1), 5.0) : consumer;
  }

  /**
   * @param enabled whether this service has an outbox table and relays it to Kafka
   * @param interval the pause between two rounds of the relay
   * @param batch the most events sent in one round
   * @param retentionDays published events older than this are deleted
   */
  public record Outbox(boolean enabled, Duration interval, int batch, int retentionDays) {

    public Outbox {
      interval = interval == null ? Duration.ofMillis(500) : interval;
      batch = batch <= 0 ? 100 : batch;
      retentionDays = retentionDays <= 0 ? 5 : retentionDays;
    }
  }

  /**
   * @param enabled whether this service listens to the platform's events
   * @param maxAttempts how often a failing record is tried before it is dead-lettered
   * @param initialBackoff the pause before the first retry
   * @param multiplier how much longer each pause is than the one before
   */
  public record Consumer(
      boolean enabled, int maxAttempts, Duration initialBackoff, double multiplier) {

    public Consumer {
      maxAttempts = maxAttempts <= 0 ? 4 : maxAttempts;
      initialBackoff = initialBackoff == null ? Duration.ofSeconds(1) : initialBackoff;
      multiplier = multiplier < 1 ? 5.0 : multiplier;
    }
  }
}
