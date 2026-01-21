package com.booking.orchestration.orchestration.saga;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.ParticipantUnavailableException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

/**
 * A circuit breaker for each participant the compensations call. While one is open the saga waits
 * instead of hammering a service that is down. A "no" from the participant is an answer, not a
 * failure, and does not count.
 */
@Component
public class CompensationGuard {

  private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
  private final CircuitBreakerConfig config =
      CircuitBreakerConfig.custom()
          .failureRateThreshold(50)
          .slidingWindowSize(10)
          .minimumNumberOfCalls(5)
          .waitDurationInOpenState(java.time.Duration.ofSeconds(30))
          .ignoreExceptions(ParticipantRejectedException.class)
          .build();

  /**
   * @throws ParticipantUnavailableException also when the circuit is open
   */
  public <T> T call(String participant, Supplier<T> request) {
    var breaker = breakers.computeIfAbsent(participant, name -> CircuitBreaker.of(name, config));
    try {
      return breaker.executeSupplier(request);
    } catch (CallNotPermittedException e) {
      throw new ParticipantUnavailableException(participant + " is failing; circuit is open", e);
    }
  }

  CircuitBreaker breaker(String participant) {
    return breakers.computeIfAbsent(participant, name -> CircuitBreaker.of(name, config));
  }
}
