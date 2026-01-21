package com.booking.orchestration.orchestration.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param stepTimeout how long one call to a participant may take (a step that takes longer counts
 *     as failed and is tried again)
 * @param maxStepAttempts attempts of a step before the pivot; then the saga compensates
 * @param maxForwardAttempts attempts of a step after the pivot; then a person is called
 * @param initialBackoff the wait after the first failed attempt, multiplied by `backoffMultiplier`
 *     for each one after
 * @param maxBackoff the longest wait between two attempts
 * @param recoveryBatch how many sagas one sweep takes
 */
@ConfigurationProperties("saga")
public record SagaProperties(
    Duration stepTimeout,
    int maxStepAttempts,
    int maxForwardAttempts,
    Duration initialBackoff,
    double backoffMultiplier,
    Duration maxBackoff,
    int recoveryBatch,
    Services services) {

  public record Services(URI booking, URI inventory, URI payment) {}

  public SagaProperties {
    stepTimeout = stepTimeout == null ? Duration.ofSeconds(30) : stepTimeout;
    maxStepAttempts = maxStepAttempts <= 0 ? 3 : maxStepAttempts;
    maxForwardAttempts = maxForwardAttempts <= 0 ? 8 : maxForwardAttempts;
    initialBackoff = initialBackoff == null ? Duration.ofSeconds(1) : initialBackoff;
    backoffMultiplier = backoffMultiplier <= 0 ? 5 : backoffMultiplier;
    maxBackoff = maxBackoff == null ? Duration.ofMinutes(5) : maxBackoff;
    recoveryBatch = recoveryBatch <= 0 ? 50 : recoveryBatch;
    services =
        services == null
            ? new Services(
                URI.create("http://localhost:8001"),
                URI.create("http://localhost:8002"),
                URI.create("http://localhost:8003"))
            : services;
  }

  /** The wait after attempt number `attempt` (1 for the first) has failed. */
  public Duration backoff(int attempt) {
    var millis = initialBackoff.toMillis() * Math.pow(backoffMultiplier, Math.max(0, attempt - 1));
    return Duration.ofMillis((long) Math.min(millis, maxBackoff.toMillis()));
  }

  /** How long a pod owns a saga it took: the sweep does not hand it out again before. */
  public Duration lease() {
    return stepTimeout.multipliedBy(2);
  }
}
