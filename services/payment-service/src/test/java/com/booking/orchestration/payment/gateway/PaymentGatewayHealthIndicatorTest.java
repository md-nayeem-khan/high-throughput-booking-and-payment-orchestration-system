package com.booking.orchestration.payment.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

class PaymentGatewayHealthIndicatorTest {

  private final PaymentGateway provider = mock(PaymentGateway.class);
  private final CircuitBreakerRegistry breakers = CircuitBreakerRegistry.ofDefaults();
  private final MutableClock clock = new MutableClock();
  private final PaymentGatewayHealthIndicator indicator =
      new PaymentGatewayHealthIndicator(provider, breakers, clock);

  /** A clock that the test moves. */
  static class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-01-25T12:00:00Z");

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void isUpWhenTheProviderAnswersAndTheCircuitIsClosed() {
    when(provider.reachable()).thenReturn(true);
    breakers.circuitBreaker("paymentGateway");

    var health = indicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.UP);
    assertThat(health.getDetails()).containsEntry("circuit", "CLOSED");
  }

  @Test
  void isUpWithoutACircuitYet() {
    when(provider.reachable()).thenReturn(true);

    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
  }

  @Test
  void isDownWhileTheCircuitIsOpenWithoutAskingTheProvider() {
    breakers.circuitBreaker("paymentGateway").transitionToOpenState();

    var health = indicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails()).containsEntry("circuit", "OPEN");
    verify(provider, times(0)).reachable();
  }

  @Test
  void isDownWhenTheCircuitIsForcedOpen() {
    breakers.circuitBreaker("paymentGateway").transitionToForcedOpenState();

    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void isUpWhileHalfOpen() {
    when(provider.reachable()).thenReturn(true);
    var breaker = breakers.circuitBreaker("paymentGateway");
    breaker.transitionToOpenState();
    breaker.transitionToHalfOpenState();

    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
  }

  @Test
  void isDownWhenTheProviderCannotBeReached() {
    when(provider.reachable()).thenReturn(false);

    var health = indicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails()).containsEntry("reachable", false);
  }

  @Test
  void asksTheProviderAtMostEveryTenSeconds() {
    when(provider.reachable()).thenReturn(true);

    indicator.health();
    indicator.health();
    clock.advance(Duration.ofSeconds(11));
    indicator.health();

    verify(provider, times(2)).reachable();
  }

  @Test
  void theDefaultProviderIsAlwaysReachable() {
    assertThat(new SimulatedPaymentGateway().reachable()).isTrue();
  }

  @Test
  void theHttpProviderIsReachableWhenItAnswersAtAll() {
    var server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    server.start();
    try {
      var gateway =
          new HttpPaymentGateway(
              new GatewayProperties(
                  "http",
                  server.baseUrl(),
                  "key",
                  "whsec",
                  Duration.ofSeconds(5),
                  3,
                  null,
                  2,
                  0,
                  10),
              Clock.systemUTC());
      server.stubFor(head(urlEqualTo("/")).willReturn(aResponse().withStatus(404)));
      assertThat(gateway.reachable()).isTrue();
      server.stubFor(head(urlEqualTo("/")).willReturn(aResponse().withStatus(503)));
      assertThat(gateway.reachable()).isTrue();
    } finally {
      server.stop();
    }
  }

  @Test
  void theHttpProviderIsNotReachableWhenNothingListens() {
    var server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    server.start();
    var url = server.baseUrl();
    server.stop();
    var gateway =
        new HttpPaymentGateway(
            new GatewayProperties(
                "http", url, "key", "whsec", Duration.ofSeconds(2), 3, null, 2, 0, 10),
            Clock.systemUTC());

    assertThat(gateway.reachable()).isFalse();
  }
}
