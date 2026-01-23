package com.booking.orchestration.common.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class CacheSupportTest {

  @Test
  void propertiesDefaultToTheDesign() {
    var p = CacheProperties.defaults();

    assertThat(p.l1Ttl()).isEqualTo(Duration.ofMinutes(1));
    assertThat(p.l2Ttl()).isEqualTo(Duration.ofMinutes(5));
    assertThat(p.staleTtl()).isEqualTo(Duration.ofHours(1));
    assertThat(p.warmCount()).isEqualTo(1000);
    assertThat(p.l1MaxSize()).isEqualTo(10_000);
    assertThat(p.keyPrefix()).isEqualTo("cache");
  }

  @Test
  void propertiesKeepWhatTheyAreGiven() {
    var p =
        new CacheProperties(
            Duration.ofSeconds(1), 5, Duration.ofSeconds(2), Duration.ofSeconds(3), 7, "c", "k");

    assertThat(p.l1Ttl()).isEqualTo(Duration.ofSeconds(1));
    assertThat(p.l1MaxSize()).isEqualTo(5);
    assertThat(p.warmCount()).isEqualTo(7);
    assertThat(p.invalidationChannel()).isEqualTo("c");
  }

  private static class Warmer implements CacheWarmer {
    int limit;
    final boolean fails;

    Warmer(boolean fails) {
      this.fails = fails;
    }

    @Override
    public String cache() {
      return "w";
    }

    @Override
    public int warm(int limit) {
      this.limit = limit;
      if (fails) {
        throw new IllegalStateException("no database");
      }
      return 3;
    }
  }

  @Test
  void warmupPassesTheLimitAndSurvivesAFailingWarmer() {
    var failing = new Warmer(true);
    var working = new Warmer(false);
    var meters = new SimpleMeterRegistry();

    new CacheWarmup(List.of(failing, working), 42, meters).runAll();

    assertThat(failing.limit).isEqualTo(42);
    assertThat(working.limit).isEqualTo(42);
    assertThat(meters.counter("platform.cache.warmed", "cache", "w").count()).isEqualTo(3);
  }

  @Test
  void warmupOnReadyDoesNothingWithoutWarmers() {
    new CacheWarmup(List.of(), 10, new SimpleMeterRegistry()).onReady();
  }

  @Test
  void warmupOnReadyRunsTheWarmersInTheBackground() throws Exception {
    var working = new Warmer(false);

    new CacheWarmup(List.of(working), 9, new SimpleMeterRegistry()).onReady();

    org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> working.limit == 9);
  }
}
