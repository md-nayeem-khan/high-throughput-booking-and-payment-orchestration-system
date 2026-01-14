package com.booking.orchestration.apigateway.ratelimit;

import java.time.Duration;
import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.booking.orchestration.apigateway.config.GatewayProperties.Limit;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Token buckets shared by all gateway instances. The Lua script makes each take atomic. */
@Component
@RequiredArgsConstructor
class RedisTokenBucket {

  @SuppressWarnings("rawtypes")
  private static final RedisScript<List> TAKE =
      RedisScript.of(new ClassPathResource("scripts/token-bucket.lua"), List.class);

  private final ReactiveStringRedisTemplate redis;

  Mono<RateLimitDecision> take(String key, Limit limit) {
    var arguments =
        List.of(String.valueOf(limit.capacity()), String.valueOf(limit.window().toMillis()));
    return redis
        .execute(TAKE, List.of(key), arguments)
        .single()
        .map(
            reply ->
                new RateLimitDecision(
                    number(reply, 0) == 1,
                    number(reply, 1),
                    Duration.ofMillis(number(reply, 2)),
                    Duration.ofMillis(number(reply, 3))));
  }

  private static long number(List<?> reply, int index) {
    return ((Number) reply.get(index)).longValue();
  }
}
