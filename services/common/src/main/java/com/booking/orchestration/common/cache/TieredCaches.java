package com.booking.orchestration.common.cache;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

/** Creates the caches of a service, and finds them again by name. */
public class TieredCaches {

  private final CacheProperties properties;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final MeterRegistry meters;
  private final Map<String, TieredCache<?>> byName = new ConcurrentHashMap<>();
  private final CacheInvalidation invalidation;

  /**
   * @param redis null to keep the caches in memory only
   */
  public TieredCaches(
      CacheProperties properties,
      StringRedisTemplate redis,
      ObjectMapper json,
      MeterRegistry meters) {
    this.properties = properties;
    this.redis = redis;
    this.json = json;
    this.meters = meters;
    this.invalidation =
        redis == null ? null : new CacheInvalidation(redis, properties.invalidationChannel(), this);
  }

  /** The link to the other instances, or null for caches of memory only. */
  CacheInvalidation invalidation() {
    return invalidation;
  }

  /**
   * Creates the cache called {@code name}. Create each once, at start.
   *
   * @param versionOf the version of a value, so that an older write cannot replace a newer one; or
   *     null if the values are not versioned
   */
  public <V> TieredCache<V> create(String name, Class<V> type, ToLongFunction<V> versionOf) {
    var cache =
        new TieredCache<>(name, type, properties, redis, json, meters, invalidation, versionOf);
    if (byName.putIfAbsent(name, cache) != null) {
      throw new IllegalStateException("There is already a cache called " + name);
    }
    return cache;
  }

  Optional<TieredCache<?>> find(String name) {
    return Optional.ofNullable(byName.get(name));
  }

  public CacheProperties properties() {
    return properties;
  }
}
