package com.booking.orchestration.inventory.service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.zset.Aggregate;
import org.springframework.data.redis.connection.zset.Weights;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Which items will be looked at next, from how they were looked at before: the input of the cache
 * warming (AvailabilityCache).
 *
 * <p>Each pod counts the availability reads of each item and adds them, every minute, to a sorted
 * set per hour in Redis, kept 8 days. The forecast for the coming hour weighs:
 *
 * <ul>
 *   <li>this hour so far (1.0) and the last hour (0.5): what is busy now;
 *   <li>the coming hour yesterday (0.3) and a week ago (0.2): what the time of day and the day of
 *       the week bring, such as an evening on-sale, before its first read.
 * </ul>
 *
 * Without Redis, the pod's own counts, in memory.
 */
@Slf4j
@Component
public final class DemandForecast {

  /** The braces keep every hour in one Redis Cluster slot, as ZUNIONSTORE needs. */
  static final String PREFIX = "inventory:{demand}:";

  /** Hours from now, and how much each counts. */
  static final long[] HOURS = {0, -1, -23, -167};

  static final double[] WEIGHTS = {1.0, 0.5, 0.3, 0.2};

  private static final Duration KEEP = Duration.ofDays(8);

  private final ConcurrentHashMap<String, LongAdder> pending = new ConcurrentHashMap<>();
  private final Map<Long, Map<String, Long>> inMemory = new ConcurrentHashMap<>();
  private final StringRedisTemplate redis;
  private final Clock clock;
  private final MeterRegistry meters;

  DemandForecast(
      ObjectProvider<StringRedisTemplate> redis,
      @Value("${platform.redis.enabled:true}") boolean useRedis,
      ObjectProvider<Clock> clock,
      MeterRegistry meters) {
    this.redis = useRedis ? redis.getIfAvailable() : null;
    this.clock = clock.getIfAvailable(Clock::systemUTC);
    this.meters = meters;
  }

  /** One read of the item's availability. */
  public void accessed(String itemId) {
    pending.computeIfAbsent(itemId, id -> new LongAdder()).increment();
  }

  /** Adds the reads counted since the last time to the current hour. */
  @Scheduled(
      fixedDelayString = "${inventory.cache-warming.flush-interval:PT1M}",
      initialDelayString = "${inventory.cache-warming.flush-interval:PT1M}")
  public void flush() {
    var counts = new HashMap<String, Long>();
    for (var itemId : pending.keySet()) {
      var adder = pending.remove(itemId);
      if (adder != null && adder.sum() > 0) {
        counts.put(itemId, adder.sum());
      }
    }
    if (counts.isEmpty()) {
      return;
    }
    var hour = hour();
    if (redis == null) {
      var thisHour = inMemory.computeIfAbsent(hour, h -> new ConcurrentHashMap<>());
      counts.forEach((itemId, n) -> thisHour.merge(itemId, n, Long::sum));
      inMemory.keySet().removeIf(h -> h < hour + HOURS[HOURS.length - 1]);
      return;
    }
    var key = bytes(key(hour));
    try {
      redis.executePipelined(
          (RedisCallback<Object>)
              connection -> {
                counts.forEach(
                    (itemId, n) -> connection.zSetCommands().zIncrBy(key, n, bytes(itemId)));
                connection.keyCommands().expire(key, KEEP.toSeconds());
                return null;
              });
    } catch (RuntimeException e) {
      // A minute of counts is lost; the forecast leans on the other hours
      meters.counter("inventory.demand.errors", "operation", "flush").increment();
      log.warn("Could not add the item reads to the demand forecast: {}", e.toString());
    }
  }

  /** The {@code limit} items most likely to be read in the coming hour, the likeliest first. */
  public List<String> top(int limit) {
    var hour = hour();
    if (redis == null) {
      return topInMemory(hour, limit);
    }
    var keys = new ArrayList<String>(HOURS.length);
    for (var offset : HOURS) {
      keys.add(key(hour + offset));
    }
    var forecast = PREFIX + "forecast:" + UUID.randomUUID();
    try {
      var zsets = redis.opsForZSet();
      zsets.unionAndStore(
          keys.get(0), keys.subList(1, keys.size()), forecast, Aggregate.SUM, Weights.of(WEIGHTS));
      var top = zsets.reverseRange(forecast, 0, limit - 1L);
      return top == null ? List.of() : List.copyOf(top);
    } catch (RuntimeException e) {
      meters.counter("inventory.demand.errors", "operation", "forecast").increment();
      log.warn("Could not forecast the demand; warming by bookings only: {}", e.toString());
      return List.of();
    } finally {
      try {
        redis.delete(forecast);
      } catch (RuntimeException e) {
        log.debug("Could not delete {}: {}", forecast, e.toString());
      }
    }
  }

  private List<String> topInMemory(long hour, int limit) {
    var scores = new HashMap<String, Double>();
    for (var i = 0; i < HOURS.length; i++) {
      var weight = WEIGHTS[i];
      inMemory
          .getOrDefault(hour + HOURS[i], Map.of())
          .forEach((itemId, n) -> scores.merge(itemId, n * weight, Double::sum));
    }
    return scores.entrySet().stream()
        .sorted(
            Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder())
                .thenComparing(Map.Entry.comparingByKey()))
        .limit(limit)
        .map(Map.Entry::getKey)
        .toList();
  }

  /** Hours since the epoch, in UTC. */
  private long hour() {
    return clock.instant().getEpochSecond() / 3600;
  }

  static String key(long hour) {
    return PREFIX + hour;
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
