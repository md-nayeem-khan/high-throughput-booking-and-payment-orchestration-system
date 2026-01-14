package com.booking.orchestration.apigateway.ratelimit;

import java.time.Duration;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.booking.orchestration.apigateway.config.GatewayProperties.Limit;
import com.booking.orchestration.apigateway.error.ApiErrorWriter;
import com.booking.orchestration.apigateway.error.ErrorCode;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Applies a rate limit to a request. Fails open: without Redis, requests pass and are counted with
 * {@code outcome="error"}, which is what the alert watches (docs/failure-scenarios.md, 4.3).
 */
@Slf4j
@Component
public class RateLimitGuard {

  private final RedisTokenBucket buckets;
  private final ApiErrorWriter errors;
  private final MeterRegistry metrics;
  private final CircuitBreaker redisBreaker;

  RateLimitGuard(
      RedisTokenBucket buckets,
      ApiErrorWriter errors,
      MeterRegistry metrics,
      CircuitBreakerRegistry breakers) {
    this.buckets = buckets;
    this.errors = errors;
    this.metrics = metrics;
    this.redisBreaker = breakers.circuitBreaker("rate-limiter");
    this.redisBreaker
        .getEventPublisher()
        .onError(e -> log.debug("Rate limit check failed", e.getThrowable()))
        .onStateTransition(
            e -> {
              if (e.getStateTransition().getToState() == CircuitBreaker.State.OPEN) {
                log.error("Redis is failing; requests pass without rate limits");
              } else if (e.getStateTransition().getToState() == CircuitBreaker.State.CLOSED) {
                log.info("Redis is back; rate limits apply again");
              }
            });
  }

  /** Passes the request on, or answers 429 if the bucket {@code name}/{@code key} is empty. */
  public Mono<Void> filter(
      ServerWebExchange exchange, WebFilterChain chain, String name, String key, Limit limit) {
    return buckets
        .take("rate-limit:" + name + ":" + key, limit)
        .transformDeferred(CircuitBreakerOperator.of(redisBreaker))
        .map(Optional::of)
        .onErrorReturn(Optional.empty())
        .flatMap(
            decision -> {
              count(name, decision);
              return decision
                  .filter(taken -> !taken.allowed())
                  .map(rejected -> reject(exchange, limit, rejected))
                  .orElseGet(() -> chain.filter(exchange));
            });
  }

  private void count(String name, Optional<RateLimitDecision> decision) {
    var outcome = decision.map(d -> d.allowed() ? "allowed" : "rejected").orElse("error");
    metrics.counter("gateway.rate.limit.requests", "limit", name, "outcome", outcome).increment();
  }

  private Mono<Void> reject(ServerWebExchange exchange, Limit limit, RateLimitDecision decision) {
    var headers = exchange.getResponse().getHeaders();
    headers.set(HttpHeaders.RETRY_AFTER, wholeSeconds(decision.retryAfter()));
    headers.set("RateLimit-Limit", String.valueOf(limit.capacity()));
    headers.set("RateLimit-Remaining", String.valueOf(decision.remaining()));
    headers.set("RateLimit-Reset", wholeSeconds(decision.reset()));
    return errors.write(
        exchange, ErrorCode.RATE_LIMITED, "Rate limit exceeded. Retry after the given delay.");
  }

  /** Rounds up, so a client that waits this long never arrives early. */
  private static String wholeSeconds(Duration duration) {
    return String.valueOf(duration.plusMillis(999).toSeconds());
  }
}
