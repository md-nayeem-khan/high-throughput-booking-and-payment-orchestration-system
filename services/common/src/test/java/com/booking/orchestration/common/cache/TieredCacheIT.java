package com.booking.orchestration.common.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class TieredCacheIT {

  record Item(String id, int available, long version) {}

  static final ObjectMapper JSON = new ObjectMapper();

  static LettuceConnectionFactory connections;
  static StringRedisTemplate redis;
  static RedisMessageListenerContainer listeners;

  /** Two instances of a service: each has its own memory, and both share the Redis. */
  static TieredCaches first;

  static TieredCaches second;

  @BeforeAll
  static void start() {
    connections = RedisContainer.connections(true);
    redis = RedisContainer.template(connections);
    first = new TieredCaches(CacheProperties.defaults(), redis, JSON, new SimpleMeterRegistry());
    second = new TieredCaches(CacheProperties.defaults(), redis, JSON, new SimpleMeterRegistry());
    listeners = new RedisMessageListenerContainer();
    listeners.setConnectionFactory(connections);
    for (var caches : new TieredCaches[] {first, second}) {
      listeners.addMessageListener(
          caches.invalidation(),
          new org.springframework.data.redis.listener.ChannelTopic(
              caches.invalidation().channel()));
    }
    listeners.afterPropertiesSet();
    listeners.start();
  }

  @AfterAll
  static void stop() throws Exception {
    listeners.destroy();
    connections.destroy();
  }

  private static String name() {
    return "items-" + UUID.randomUUID();
  }

  private static TieredCache<Item> cache(TieredCaches caches, String name) {
    return caches.create(name, Item.class, Item::version);
  }

  @Test
  void writesThroughToRedisSoAnotherInstanceReadsIt() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);

    a.put("x", new Item("x", 9, 1));

    assertThat(b.find("x")).contains(new Item("x", 9, 1));
  }

  @Test
  void answersFromMemoryBeforeRedis() {
    var name = name();
    var a = cache(first, name);
    a.put("x", new Item("x", 9, 1));
    redis.delete(redis.keys("cache:*" + name + "*"));

    assertThat(a.find("x")).isPresent();
  }

  @Test
  void anOlderVersionNeverReplacesANewerOne() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);

    a.put("x", new Item("x", 8, 2));
    b.put("x", new Item("x", 9, 1));

    assertThat(a.find("x")).contains(new Item("x", 8, 2));
    assertThat(redis.opsForValue().get("cache:{" + name + ":x}:live")).contains("\"version\":2");
  }

  @Test
  void aNewerVersionReplacesTheOldOne() {
    var name = name();
    var a = cache(first, name);

    a.put("x", new Item("x", 9, 1));
    a.put("x", new Item("x", 8, 2));

    assertThat(a.find("x")).contains(new Item("x", 8, 2));
  }

  @Test
  void aWriteMakesOtherInstancesDropTheirMemoryCopy() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);
    a.put("x", new Item("x", 9, 1));
    assertThat(b.find("x")).isPresent();

    a.put("x", new Item("x", 5, 2));

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(b.find("x")).contains(new Item("x", 5, 2)));
  }

  @Test
  void evictRemovesTheEntryEverywhere() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);
    a.put("x", new Item("x", 9, 1));
    assertThat(b.find("x")).isPresent();

    a.evict("x");

    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(b.find("x")).isEmpty());
    assertThat(a.find("x")).isEmpty();
  }

  @Test
  void loadsOnAMissAndCachesTheResult() {
    var a = cache(first, name());
    var loads = new AtomicInteger();

    var one = a.get("x", () -> new Item("x", loads.incrementAndGet(), 1));
    var two = a.get("x", () -> new Item("x", loads.incrementAndGet(), 1));

    assertThat(one).isEqualTo(two);
    assertThat(loads).hasValue(1);
  }

  @Test
  void doesNotCacheNothing() {
    var a = cache(first, name());

    assertThat(a.get("x", () -> null)).isNull();
    assertThat(a.find("x")).isEmpty();
  }

  @Test
  void servesTheLastKnownValueWhenTheSourceFails() {
    var a = cache(first, name());
    a.put("x", new Item("x", 9, 1));
    a.evict("x");

    var lookup =
        a.lookup(
            "x",
            () -> {
              throw new IllegalStateException("database down");
            },
            e -> true);

    assertThat(lookup.stale()).isTrue();
    assertThat(lookup.value()).isEqualTo(new Item("x", 9, 1));
  }

  @Test
  void staleValueSurvivesInRedisForAnotherInstance() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);
    a.put("x", new Item("x", 9, 1));
    a.evict("x");

    assertThat(b.stale("x")).contains(new Item("x", 9, 1));
  }

  @Test
  void rethrowsWhenThereIsNothingStaleOrTheFailureIsNotAcceptable() {
    var a = cache(first, name());
    a.put("known", new Item("known", 1, 1));
    a.evict("known");

    assertThatThrownBy(
            () ->
                a.lookup(
                    "unknown",
                    () -> {
                      throw new IllegalStateException("down");
                    },
                    e -> true))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                a.lookup(
                    "known",
                    () -> {
                      throw new IllegalArgumentException("no such item");
                    },
                    e -> e instanceof IllegalStateException))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aLookupReturnsTheLoadedValueAndAHitWithoutLoading() {
    var a = cache(first, name());

    var loaded = a.lookup("x", () -> new Item("x", 1, 1), e -> true);
    var cached = a.lookup("x", () -> new Item("x", 2, 1), e -> true);

    assertThat(loaded.value().available()).isEqualTo(1);
    assertThat(cached.value().available()).isEqualTo(1);
    assertThat(cached.stale()).isFalse();
  }

  @Test
  void reachesTheTargetHitRateOnARepeatedWorkload() {
    var a = cache(first, name());
    var loads = new AtomicInteger();
    // 100 items read 20 times each, in turn: only the first read of each can miss
    for (var round = 0; round < 20; round++) {
      for (var i = 0; i < 100; i++) {
        a.get("item-" + i, () -> new Item("x", loads.incrementAndGet(), 1));
      }
    }

    assertThat(a.hitRatio()).isGreaterThanOrEqualTo(0.8);
    assertThat(loads).hasValue(100);
  }

  @Test
  void hitRatioIsZeroBeforeAnyRead() {
    assertThat(cache(first, name()).hitRatio()).isZero();
  }

  @Test
  void refusesTwoCachesWithOneName() {
    var name = name();
    cache(first, name);

    assertThatThrownBy(() -> cache(first, name)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void keepsWorkingInMemoryWhenRedisIsDown() {
    var down = RedisContainer.connections(false);
    var caches =
        new TieredCaches(
            CacheProperties.defaults(),
            RedisContainer.template(down),
            JSON,
            new SimpleMeterRegistry());
    var a = caches.create(name(), Item.class, Item::version);

    a.put("x", new Item("x", 9, 1));

    assertThat(a.find("x")).contains(new Item("x", 9, 1));
    assertThat(a.find("y")).isEmpty();
    assertThat(a.stale("y")).isEmpty();
    a.evict("x");
    assertThat(a.find("x")).isEmpty();
    down.destroy();
  }

  @Test
  void aCacheOfMemoryOnlyNeedsNoRedis() {
    var caches =
        new TieredCaches(CacheProperties.defaults(), null, JSON, new SimpleMeterRegistry());
    var a = caches.create(name(), Item.class, null);

    a.put("x", new Item("x", 9, 1));

    assertThat(caches.invalidation()).isNull();
    assertThat(a.find("x")).isPresent();
    assertThat(a.stale("x")).isPresent();
    a.evict("x");
    assertThat(a.find("x")).isEmpty();
    assertThat(a.name()).startsWith("items-");
    assertThat(caches.properties().warmCount()).isEqualTo(1000);
  }

  @Test
  void primingFillsTheCacheWithoutTellingTheOthers() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);
    b.put("x", new Item("x", 9, 1));
    assertThat(b.find("x")).isPresent();

    a.prime("x", new Item("x", 7, 2));
    a.prime("y", new Item("y", 3, 1));

    // b's copy in memory stays until it expires; Redis has the new one
    assertThat(b.find("x")).contains(new Item("x", 9, 1));
    assertThat(redis.opsForValue().get("cache:{" + name + ":x}:live")).contains("\"version\":2");
    assertThat(b.find("y")).contains(new Item("y", 3, 1));
  }

  @Test
  void primingWithAnOlderVersionChangesNothing() {
    var name = name();
    var a = cache(first, name);
    var b = cache(second, name);
    a.put("x", new Item("x", 8, 2));

    // A warm-up that read a replica a moment behind
    b.prime("x", new Item("x", 9, 1));

    assertThat(a.find("x")).contains(new Item("x", 8, 2));
    assertThat(b.find("x")).contains(new Item("x", 8, 2));
  }

  @Test
  void expiringNamesTheEntriesMissingOrAboutToExpire() {
    var name = name();
    var a = cache(first, name);
    a.put("fresh", new Item("fresh", 1, 1));
    a.put("old", new Item("old", 1, 1));
    redis.expire("cache:{" + name + ":old}:live", Duration.ofSeconds(30));
    a.put("forever", new Item("forever", 1, 1));
    redis.persist("cache:{" + name + ":forever}:live");

    assertThat(a.expiring(List.of("fresh", "old", "missing", "forever"), Duration.ofMinutes(1)))
        .containsExactly("old", "missing", "forever");
    assertThat(a.expiring(List.of(), Duration.ofMinutes(1))).isEmpty();
  }

  @Test
  void withoutRedisWhatIsNotInMemoryIsExpiring() {
    var caches =
        new TieredCaches(CacheProperties.defaults(), null, JSON, new SimpleMeterRegistry());
    var a = caches.create(name(), Item.class, Item::version);
    a.prime("x", new Item("x", 1, 1));

    assertThat(a.expiring(List.of("x", "y"), Duration.ofMinutes(1))).containsExactly("y");
    assertThat(a.find("x")).isPresent();
  }

  @Test
  void withRedisDownEverythingIsExpiring() {
    var down = RedisContainer.connections(false);
    var meters = new SimpleMeterRegistry();
    var caches =
        new TieredCaches(CacheProperties.defaults(), RedisContainer.template(down), JSON, meters);
    var a = caches.create(name(), Item.class, Item::version);

    assertThat(a.expiring(List.of("x", "y"), Duration.ofMinutes(1))).containsExactly("x", "y");
    assertThat(meters.get("platform.cache.errors").tag("operation", "ttl").counter().count())
        .isEqualTo(1);
    down.destroy();
  }

  @Test
  void ignoresMessagesThatItDoesNotUnderstand() {
    var caches =
        new TieredCaches(CacheProperties.defaults(), redis, JSON, new SimpleMeterRegistry());
    var invalidation = caches.invalidation();

    invalidation.onMessage(message("garbage"), null);
    invalidation.onMessage(message("someone|no-such-cache|key"), null);

    assertThat(invalidation.channel()).isEqualTo("platform:cache:invalidate");
  }

  private static org.springframework.data.redis.connection.Message message(String body) {
    return new org.springframework.data.redis.connection.DefaultMessage(
        new byte[0], body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }
}
