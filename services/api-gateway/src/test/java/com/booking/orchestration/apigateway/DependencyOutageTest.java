package com.booking.orchestration.apigateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/** Nothing listens on port 1, so Redis and the identity provider are both down. */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "JWT_JWK_SET_URI=http://localhost:1/jwks",
      "JWT_ISSUER=" + TestIdentityProvider.ISSUER,
      "management.server.port=0",
      "spring.data.redis.port=1",
      "gateway.rate-limits.ip.capacity=1",
      "resilience4j.circuitbreaker.instances.rate-limiter.minimum-number-of-calls=3"
    })
class DependencyOutageTest {

  @Autowired private WebTestClient http;
  @Autowired private MeterRegistry metrics;
  @Autowired private CircuitBreakerRegistry breakers;

  @Test
  void rateLimitsFailOpenWithoutRedis() {
    var client = http.mutate().responseTimeout(Duration.ofSeconds(30)).build();
    for (int i = 0; i < 5; i++) {
      client.get().uri("/api/v1/bookings").exchange().expectStatus().isUnauthorized();
    }

    var failures =
        metrics.counter("gateway.rate.limit.requests", "limit", "ip", "outcome", "error");
    assertThat(failures.count()).isGreaterThanOrEqualTo(5);
    assertThat(breakers.circuitBreaker("rate-limiter").getState())
        .isEqualTo(CircuitBreaker.State.OPEN);
  }

  @Test
  void reportsUnreachableSigningKeysAsOutageAndNotAsBadToken() {
    http.mutate()
        .responseTimeout(Duration.ofSeconds(30))
        .build()
        .get()
        .uri("/api/v1/bookings")
        .headers(h -> h.setBearerAuth(new TestIdentityProvider().tokenFor("alice")))
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        .expectBody()
        .jsonPath("$.code")
        .isEqualTo("SERVICE_UNAVAILABLE");
  }
}
