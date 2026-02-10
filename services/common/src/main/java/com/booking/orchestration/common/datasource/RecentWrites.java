package com.booking.orchestration.common.datasource;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * When each caller last committed a write to this service's database, for read-your-writes. Kept in
 * Redis, so that a read on another pod knows of it too, or in memory where there is no Redis.
 */
public interface RecentWrites {

  void wrote(String caller, Instant at);

  /**
   * The time of the caller's last write, if it is recent; a time in the future when it cannot be
   * known (Redis is down), which sends the read to the primary.
   */
  Optional<Instant> lastWrite(String caller);

  /** For one pod: no Redis. */
  static RecentWrites inMemory(Duration remember) {
    Cache<String, Instant> writes = Caffeine.newBuilder().expireAfterWrite(remember).build();
    return new RecentWrites() {
      @Override
      public void wrote(String caller, Instant at) {
        writes.asMap().merge(caller, at, (a, b) -> a.isAfter(b) ? a : b);
      }

      @Override
      public Optional<Instant> lastWrite(String caller) {
        return Optional.ofNullable(writes.getIfPresent(caller));
      }
    };
  }

  /** Shared by the pods of a service through Redis; {@code service} keeps services apart. */
  static RecentWrites redis(
      StringRedisTemplate redis, String service, Duration remember, MeterRegistry meters) {
    return new RedisRecentWrites(redis, "platform:db:wrote:" + service + ":", remember, meters);
  }

  @Slf4j
  final class RedisRecentWrites implements RecentWrites {

    private final StringRedisTemplate redis;
    private final String prefix;
    private final Duration remember;
    private final MeterRegistry meters;

    RedisRecentWrites(
        StringRedisTemplate redis, String prefix, Duration remember, MeterRegistry meters) {
      this.redis = redis;
      this.prefix = prefix;
      this.remember = remember;
      this.meters = meters;
    }

    @Override
    public void wrote(String caller, Instant at) {
      try {
        redis.opsForValue().set(prefix + caller, Long.toString(at.toEpochMilli()), remember);
      } catch (RuntimeException e) {
        // The next read of this caller may then come from a replica without the write; counted
        failed("write", e);
      }
    }

    @Override
    public Optional<Instant> lastWrite(String caller) {
      try {
        var millis = redis.opsForValue().get(prefix + caller);
        return Optional.ofNullable(millis).map(m -> Instant.ofEpochMilli(Long.parseLong(m)));
      } catch (RuntimeException e) {
        failed("read", e);
        return Optional.of(Instant.MAX);
      }
    }

    private void failed(String operation, RuntimeException e) {
      meters.counter("platform.db.recent.writes.errors", "operation", operation).increment();
      log.warn("Could not {} the caller's last write in Redis: {}", operation, e.toString());
    }
  }
}
