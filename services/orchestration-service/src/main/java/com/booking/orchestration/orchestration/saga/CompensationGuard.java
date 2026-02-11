package com.booking.orchestration.orchestration.saga;

import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.ParticipantUnavailableException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * A circuit breaker for each participant the compensations call. While one is open the saga waits
 * instead of hammering a service that is down. A "no" from the participant is an answer, not a
 * failure, and does not count. The breakers live in the application's registry, so their state is
 * exported as resilience4j_circuitbreaker_state and the CircuitBreakerOpen alert sees them.
 */
@Component
public class CompensationGuard {

  private final CircuitBreakerRegistry breakers;
  private final CircuitBreakerConfig config =
      CircuitBreakerConfig.custom()
          .failureRateThreshold(50)
          .slidingWindowSize(10)
          .minimumNumberOfCalls(5)
          .waitDurationInOpenState(java.time.Duration.ofSeconds(30))
          .ignoreExceptions(ParticipantRejectedException.class)
          .build();

  public CompensationGuard(CircuitBreakerRegistry breakers) {
    this.breakers = breakers;
  }

  /**
   * @throws ParticipantUnavailableException also when the circuit is open
   */
  public <T> T call(String participant, Supplier<T> request) {
    var breaker = breakers.circuitBreaker(participant, config);
    try {
      return breaker.executeSupplier(request);
    } catch (CallNotPermittedException e) {
      throw new ParticipantUnavailableException(participant + " is failing; circuit is open", e);
    }
  }

  CircuitBreaker breaker(String participant) {
    return breakers.circuitBreaker(participant, config);
  }
}
