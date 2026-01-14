package com.booking.orchestration.apigateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.booking.orchestration.apigateway.config.GatewayProperties.Limit;

import reactor.core.publisher.Flux;

@Testcontainers
class RedisTokenBucketIT {

  @Container
  private static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

  private static LettuceConnectionFactory connections;
  private static RedisTokenBucket buckets;

  @BeforeAll
  static void connect() {
    connections = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getFirstMappedPort());
    connections.afterPropertiesSet();
    connections.start();
    buckets = new RedisTokenBucket(new ReactiveStringRedisTemplate(connections));
  }

  @AfterAll
  static void disconnect() {
    connections.destroy();
  }

  @Test
  void allowsExactlyTheCapacityUnderConcurrency() {
    var limit = new Limit(100, Duration.ofHours(1));

    var allowed =
        Flux.range(0, 500)
            .flatMap(i -> buckets.take("concurrent", limit), 64)
            .filter(RateLimitDecision::allowed)
            .count()
            .block();

    assertThat(allowed).isEqualTo(100);
  }

  @Test
  void refillsGraduallyAndForgetsIdleBuckets() throws InterruptedException {
    var limit = new Limit(2, Duration.ofSeconds(4));
    assertThat(take(limit).remaining()).isEqualTo(1);
    assertThat(take(limit).allowed()).isTrue();
    var rejected = take(limit);
    assertThat(rejected.allowed()).isFalse();
    assertThat(rejected.retryAfter()).isBetween(Duration.ofMillis(1), Duration.ofSeconds(2));

    Thread.sleep(rejected.retryAfter().toMillis() + 5);

    var retried = take(limit);
    assertThat(retried.allowed()).isTrue();
    assertThat(retried.remaining()).isZero(); // one token came back, not the whole bucket
    assertThat(new ReactiveStringRedisTemplate(connections).getExpire("refill").block())
        .isBetween(Duration.ofMillis(1), limit.window());
  }

  private static RateLimitDecision take(Limit limit) {
    return buckets.take("refill", limit).block();
  }
}
