package com.booking.orchestration.common.cache;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * A cache of two levels: a Caffeine cache in the memory of the instance (L1) in front of Redis
 * shared by all instances (L2). Writes go through both, and tell the other instances to drop their
 * copy. A copy of the last known value outlives both, to be served when the source of the data is
 * down.
 *
 * <p>An entry carries the version of what it holds, and an older version never replaces a newer
 * one, so two writers racing each other cannot leave the cache behind the database. Redis failures
 * never fail a call: the level is skipped and counted.
 */
@Slf4j
public final class TieredCache<V> {

  /** What is stored: the value and the version it was read at. */
  public record Entry<V>(long version, V value) {}

  /** Overwrites unless the stored copy is of a newer version; the stale key keeps the version. */
  private static final RedisScript<Long> PUT_IF_NOT_OLDER =
      new DefaultRedisScript<>(
          """
          local current = redis.call('GET', KEYS[2])
          if current then
            local stored = cjson.decode(current)['version']
            if stored and tonumber(stored) > tonumber(ARGV[2]) then return 0 end
          end
          redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[3])
          redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[4])
          return 1
          """,
          Long.class);

  private final String name;
  private final CacheProperties properties;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final MeterRegistry meters;
  private final CacheInvalidation invalidation;
  private final ToLongFunction<V> versionOf;
  private final JavaType entryType;
  private final Cache<String, Entry<V>> local;
  private final Cache<String, Entry<V>> localStale;
  private final AtomicLong hits = new AtomicLong();
  private final AtomicLong misses = new AtomicLong();

  /**
   * @param redis null for a cache of memory only
   * @param invalidation null when there is no Redis to tell the other instances through
   * @param versionOf the version of a value, or null if values are not versioned
   */
  TieredCache(
      String name,
      Class<V> type,
      CacheProperties properties,
      StringRedisTemplate redis,
      ObjectMapper json,
      MeterRegistry meters,
      CacheInvalidation invalidation,
      ToLongFunction<V> versionOf) {
    this.name = name;
    this.properties = properties;
    this.redis = redis;
    this.json = json;
    this.meters = meters;
    this.invalidation = invalidation;
    this.versionOf = versionOf == null ? value -> 0L : versionOf;
    this.entryType = json.getTypeFactory().constructParametricType(Entry.class, type);
    this.local =
        Caffeine.newBuilder()
            .maximumSize(properties.l1MaxSize())
            .expireAfterWrite(properties.l1Ttl())
            .build();
    this.localStale =
        Caffeine.newBuilder()
            .maximumSize(properties.l1MaxSize())
            .expireAfterWrite(properties.staleTtl())
            .build();
  }

  public String name() {
    return name;
  }

  /** The cached value from either level, or empty. */
  public Optional<V> find(String key) {
    var inMemory = local.getIfPresent(key);
    if (inMemory != null) {
      count("l1");
      return Optional.of(inMemory.value());
    }
    var remote = readRemote(liveKey(key));
    if (remote != null) {
      keepNewest(local, key, remote);
      count("l2");
      return Optional.of(remote.value());
    }
    count("miss");
    return Optional.empty();
  }

  /** The cached value, or what {@code loader} returns, which is then cached. */
  public V get(String key, Supplier<V> loader) {
    return find(key)
        .orElseGet(
            () -> {
              var loaded = loader.get();
              if (loaded != null) {
                put(key, loaded);
              }
              return loaded;
            });
  }

  /**
   * Like {@link #get}, but when the loader fails with an exception that {@code staleOn} accepts and
   * a last known value exists, returns that instead, marked as stale.
   */
  public Lookup<V> lookup(String key, Supplier<V> loader, Predicate<RuntimeException> staleOn) {
    var cached = find(key);
    if (cached.isPresent()) {
      return new Lookup<>(cached.get(), false);
    }
    try {
      var loaded = loader.get();
      if (loaded != null) {
        put(key, loaded);
      }
      return new Lookup<>(loaded, false);
    } catch (RuntimeException e) {
      var last = staleOn.test(e) ? stale(key) : Optional.<V>empty();
      if (last.isEmpty()) {
        throw e;
      }
      count("stale");
      log.warn("Serving a stale {} for {}: {}", name, key, e.toString());
      return new Lookup<>(last.get(), true);
    }
  }

  /** The last known value, however old, as long as the stale TTL has not run out. */
  public Optional<V> stale(String key) {
    var inMemory = localStale.getIfPresent(key);
    var remote = readRemote(staleKey(key));
    if (inMemory == null && remote == null) {
      return Optional.empty();
    }
    if (inMemory == null || remote != null && remote.version() > inMemory.version()) {
      return Optional.of(remote.value());
    }
    return Optional.of(inMemory.value());
  }

  /** Writes through: both levels and the stale copy, then tells the other instances. */
  public void put(String key, V value) {
    var entry = new Entry<>(versionOf.applyAsLong(value), value);
    keepNewest(local, key, entry);
    keepNewest(localStale, key, entry);
    writeRemote(key, entry);
    publish(key);
  }

  /**
   * Fills the cache ahead of reads (a warm-up): like {@link #put}, but the other instances are not
   * told, since nothing changed. An older version than the one cached is ignored, so a warm-up that
   * read a replica cannot put back what a change has replaced.
   */
  public void prime(String key, V value) {
    var entry = new Entry<>(versionOf.applyAsLong(value), value);
    // Redis may know of a newer version than this instance has seen: keep it only if accepted
    if (writeRemote(key, entry) == Remote.REFUSED) {
      return;
    }
    keepNewest(local, key, entry);
    keepNewest(localStale, key, entry);
  }

  /**
   * Of {@code keys}, those not cached or due to expire within {@code within}: the ones a refresh
   * ahead of expiry should load. Without Redis, those not in this instance's memory; when Redis
   * fails, all of them.
   */
  public List<String> expiring(Collection<String> keys, Duration within) {
    if (keys.isEmpty()) {
      return List.of();
    }
    if (redis == null) {
      return keys.stream().filter(key -> local.getIfPresent(key) == null).toList();
    }
    var ordered = List.copyOf(keys);
    try {
      var ttls =
          redis.executePipelined(
              (RedisCallback<Object>)
                  connection -> {
                    for (var key : ordered) {
                      connection.keyCommands().pTtl(liveKey(key).getBytes(StandardCharsets.UTF_8));
                    }
                    return null;
                  });
      var due = new ArrayList<String>();
      for (var i = 0; i < ordered.size(); i++) {
        // -2: no such key; -1: no expiry (not set by this cache, but refresh it anyway)
        var millis = ((Number) ttls.get(i)).longValue();
        if (millis < 0 || millis <= within.toMillis()) {
          due.add(ordered.get(i));
        }
      }
      return due;
    } catch (RuntimeException e) {
      failed("ttl", e);
      return ordered;
    }
  }

  /** Drops the entry from every level and every instance; the stale copy stays. */
  public void evict(String key) {
    local.invalidate(key);
    if (redis != null) {
      try {
        redis.delete(liveKey(key));
      } catch (RuntimeException e) {
        failed("evict", e);
      }
    }
    publish(key);
  }

  /** Drops the copy in this instance's memory only: another instance changed the entry. */
  void evictLocal(String key) {
    local.invalidate(key);
  }

  /** The share of reads, so far, that a level answered. */
  public double hitRatio() {
    var total = hits.get() + misses.get();
    return total == 0 ? 0 : (double) hits.get() / total;
  }

  private static <T> void keepNewest(Cache<String, Entry<T>> cache, String key, Entry<T> entry) {
    cache
        .asMap()
        .merge(
            key, entry, (current, given) -> given.version() >= current.version() ? given : current);
  }

  private Entry<V> readRemote(String redisKey) {
    if (redis == null) {
      return null;
    }
    try {
      var text = redis.opsForValue().get(redisKey);
      return text == null ? null : json.readValue(text, entryType);
    } catch (RuntimeException | java.io.IOException e) {
      failed("read", e);
      return null;
    }
  }

  /** What became of a write to Redis. */
  private enum Remote {
    TAKEN,
    /** Redis holds a newer version. */
    REFUSED,
    /** No Redis, or it failed. */
    NONE
  }

  private Remote writeRemote(String key, Entry<V> entry) {
    if (redis == null) {
      return Remote.NONE;
    }
    try {
      var written =
          redis.execute(
              PUT_IF_NOT_OLDER,
              List.of(liveKey(key), staleKey(key)),
              json.writeValueAsString(entry),
              Long.toString(entry.version()),
              Long.toString(properties.l2Ttl().toSeconds()),
              Long.toString(properties.staleTtl().toSeconds()));
      if (written == null) {
        return Remote.NONE;
      }
      return written == 1L ? Remote.TAKEN : Remote.REFUSED;
    } catch (RuntimeException | java.io.IOException e) {
      failed("write", e);
      return Remote.NONE;
    }
  }

  private void publish(String key) {
    if (invalidation != null) {
      invalidation.publish(name, key);
    }
  }

  private void count(String result) {
    if ("miss".equals(result)) {
      misses.incrementAndGet();
    } else if (!"stale".equals(result)) {
      hits.incrementAndGet();
    }
    meters.counter("platform.cache.requests", "cache", name, "result", result).increment();
  }

  private void failed(String operation, Exception e) {
    meters.counter("platform.cache.errors", "cache", name, "operation", operation).increment();
    log.warn(
        "Redis {} failed for cache {}, continuing without it: {}", operation, name, e.toString());
  }

  // The braces make Redis Cluster keep both keys of an entry in one slot, as the script needs
  private String liveKey(String key) {
    return properties.keyPrefix() + ":{" + name + ":" + key + "}:live";
  }

  private String staleKey(String key) {
    return properties.keyPrefix() + ":{" + name + ":" + key + "}:stale";
  }
}
