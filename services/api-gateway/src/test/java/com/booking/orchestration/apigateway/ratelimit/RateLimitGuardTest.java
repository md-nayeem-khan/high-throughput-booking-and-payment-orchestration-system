package com.booking.orchestration.apigateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.booking.orchestration.apigateway.config.GatewayProperties.Limit;
import com.booking.orchestration.apigateway.error.ApiErrorWriter;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;

class RateLimitGuardTest {

  private static final Limit LIMIT = new Limit(1, Duration.ofMinutes(1));

  private final RedisTokenBucket buckets = mock(RedisTokenBucket.class);
  private final CircuitBreakerRegistry breakers =
      CircuitBreakerRegistry.of(
          CircuitBreakerConfig.custom()
              .minimumNumberOfCalls(2)
              .permittedNumberOfCallsInHalfOpenState(1)
              .build());
  private final RateLimitGuard guard =
      new RateLimitGuard(
          buckets, new ApiErrorWriter(new ObjectMapper()), new SimpleMeterRegistry(), breakers);

  @Test
  void skipsRedisDuringAnOutageAndEnforcesLimitsAfterwards() {
    when(buckets.take(any(), any())).thenReturn(Mono.error(new IllegalStateException("down")));
    for (int i = 0; i < 5; i++) {
      assertThat(send()).isEqualTo(HttpStatus.OK);
    }
    // Two failures opened the breaker; the mono of a skipped call is never subscribed to
    assertThat(breakers.circuitBreaker("rate-limiter").getMetrics().getNumberOfNotPermittedCalls())
        .isEqualTo(3);

    var empty = new RateLimitDecision(false, 0, Duration.ofSeconds(1), Duration.ofMinutes(1));
    when(buckets.take(any(), any())).thenReturn(Mono.just(empty));
    breakers.circuitBreaker("rate-limiter").transitionToHalfOpenState();

    assertThat(send()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(send()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
  }

  private HttpStatusCode send() {
    var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/bookings"));
    guard
        .filter(
            exchange,
            passed -> {
              passed.getResponse().setStatusCode(HttpStatus.OK);
              return Mono.empty();
            },
            "ip",
            "192.0.2.1",
            LIMIT)
        .block();
    return exchange.getResponse().getStatusCode();
  }
}
