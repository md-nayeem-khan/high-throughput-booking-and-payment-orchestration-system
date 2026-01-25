package com.booking.orchestration.payment.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.health.AbstractHealthIndicator;
import org.springframework.boot.actuate.health.Health;
import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * The "paymentGateway" health: DOWN while the circuit to the gateway is open, or the provider
 * cannot be reached. It is part of the "dependencies" health group, not of readiness: with the
 * gateway down the service can still show payments and takes new ones as AUTH_UNKNOWN to be settled
 * later.
 */
@Component("paymentGatewayHealthIndicator")
class PaymentGatewayHealthIndicator extends AbstractHealthIndicator {

  private static final Duration CACHE = Duration.ofSeconds(10);

  private final PaymentGateway provider;
  private final CircuitBreakerRegistry breakers;
  private final Clock clock;
  private Instant checkedAt = Instant.MIN;
  private boolean reachable;

  PaymentGatewayHealthIndicator(
      @Qualifier("providerGateway") PaymentGateway provider,
      CircuitBreakerRegistry breakers,
      Clock clock) {
    super("Payment gateway health check failed");
    this.provider = provider;
    this.breakers = breakers;
    this.clock = clock;
  }

  @Override
  protected void doHealthCheck(Health.Builder health) {
    var circuit =
        breakers
            .find(ResilientPaymentGateway.NAME)
            .map(CircuitBreaker::getState)
            .map(Enum::name)
            .orElse("CLOSED");
    health.withDetail("circuit", circuit);
    if (circuit.equals("OPEN") || circuit.equals("FORCED_OPEN")) {
      health.down();
      return;
    }
    if (reachable()) {
      health.up();
    } else {
      health.down().withDetail("reachable", false);
    }
  }

  /** The provider is asked at most every 10 s, however often health is. */
  private synchronized boolean reachable() {
    var now = clock.instant();
    if (now.isAfter(checkedAt.plus(CACHE))) {
      reachable = provider.reachable();
      checkedAt = now;
    }
    return reachable;
  }
}
