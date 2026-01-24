package com.booking.orchestration.common.resilience;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the calls to each dependency are protected. The defaults are the design's: 3 attempts for
 * inventory and the database, 5 for Kafka, 20 threads for inventory, and a circuit that opens at a
 * 50% failure rate. The payment gateway is set with {@code payment.gateway.*} in its own service.
 */
@ConfigurationProperties("platform.resilience")
public record ResilienceProperties(Dependency inventory, Dependency database, Dependency kafka) {

  /**
   * @param maxAttempts tries of one call, the first included
   * @param initialBackoff the wait before the second try; each wait is {@code multiplier} times the
   *     one before, give or take {@code jitter}
   * @param jitter the share of a wait that is random, between 0 and 1, so that clients that failed
   *     together do not all retry together
   * @param threads the size of the pool that isolates calls to the dependency
   * @param failureRateThreshold the percentage of failed calls at which the circuit opens
   * @param openFor how long the circuit stays open before it tries again
   */
  public record Dependency(
      int maxAttempts,
      Duration initialBackoff,
      double multiplier,
      double jitter,
      int threads,
      int failureRateThreshold,
      Duration openFor) {

    Dependency withDefaults(int attempts, int poolThreads) {
      return new Dependency(
          maxAttempts <= 0 ? attempts : maxAttempts,
          initialBackoff == null ? Duration.ofMillis(100) : initialBackoff,
          multiplier <= 0 ? 2.0 : multiplier,
          jitter <= 0 || jitter > 1 ? 0.5 : jitter,
          threads <= 0 ? poolThreads : threads,
          failureRateThreshold <= 0 || failureRateThreshold > 100 ? 50 : failureRateThreshold,
          openFor == null ? Duration.ofSeconds(30) : openFor);
    }
  }

  public ResilienceProperties {
    inventory = orEmpty(inventory).withDefaults(3, 20);
    database = orEmpty(database).withDefaults(3, 10);
    kafka = orEmpty(kafka).withDefaults(5, 10);
  }

  private static Dependency orEmpty(Dependency given) {
    return given == null ? new Dependency(0, null, 0, 0, 0, 0, null) : given;
  }
}
