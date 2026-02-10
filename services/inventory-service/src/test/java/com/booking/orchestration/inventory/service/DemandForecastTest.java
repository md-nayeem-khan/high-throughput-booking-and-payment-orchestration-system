package com.booking.orchestration.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The forecast in memory, and in a real Redis. */
class DemandForecastTest {

  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

  static LettuceConnectionFactory connections;

  /** A clock the test moves. */
  static final class Hours extends Clock {

    Instant now = Instant.parse("2026-02-10T18:10:00Z");

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final Hours clock = new Hours();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  @AfterAll
  static void stop() {
    if (connections != null) {
      connections.destroy();
      REDIS.stop();
    }
  }

  private static StringRedisTemplate redis() {
    if (connections == null) {
      REDIS.start();
      connections =
          new LettuceConnectionFactory(
              new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
      connections.afterPropertiesSet();
    }
    var template = new StringRedisTemplate(connections);
    template.afterPropertiesSet();
    return template;
  }

  private <T> ObjectProvider<T> provide(Class<T> type, T bean) {
    var beans = new StaticListableBeanFactory();
    if (bean != null) {
      beans.addBean(type.getSimpleName(), bean);
    }
    return beans.getBeanProvider(type);
  }

  private DemandForecast forecast(StringRedisTemplate redis) {
    return new DemandForecast(
        provide(StringRedisTemplate.class, redis),
        redis != null,
        provide(Clock.class, clock),
        meters);
  }

  private static void read(DemandForecast forecast, String itemId, int times) {
    IntStream.range(0, times).forEach(i -> forecast.accessed(itemId));
  }

  /** The same story in memory and in Redis. */
  private void ranksWhatIsReadNowAndWhatTheTimeOfDayBrings(DemandForecast forecast, String p) {
    // Yesterday, between 19:00 and 20:00, the evening on-sale
    read(forecast, p + "on-sale", 100);
    read(forecast, p + "steady", 10);
    forecast.flush();
    clock.advance(Duration.ofHours(23));
    // Today at 18:10: steady is read a little, on-sale not yet
    read(forecast, p + "steady", 10);
    forecast.flush();
    clock.advance(Duration.ofMinutes(-1));

    // Weighted: on-sale 100 x 0.3 (the coming hour, yesterday); steady 10 x 1.0
    assertThat(forecast.top(10)).containsExactly(p + "on-sale", p + "steady");
    assertThat(forecast.top(1)).containsExactly(p + "on-sale");

    // Reads now outweigh an old pattern once there are enough of them
    read(forecast, p + "steady", 50);
    forecast.flush();
    assertThat(forecast.top(10)).containsExactly(p + "steady", p + "on-sale");

    // After a week and a day, nothing of it is left
    clock.advance(Duration.ofDays(8));
    assertThat(forecast.top(10)).isEmpty();
  }

  @Test
  void inMemory() {
    clock.now = Instant.parse("2026-02-09T19:20:00Z");
    var forecast = forecast(null);
    forecast.flush();
    ranksWhatIsReadNowAndWhatTheTimeOfDayBrings(forecast, "");
  }

  @Test
  void inRedis() {
    clock.now = Instant.parse("2026-02-09T19:20:00Z");
    var redis = redis();
    var forecast = forecast(redis);
    ranksWhatIsReadNowAndWhatTheTimeOfDayBrings(forecast, "test-");

    assertThat(redis.keys(DemandForecast.PREFIX + "forecast:*")).isEmpty();
    var hour = Instant.parse("2026-02-09T19:20:00Z").getEpochSecond() / 3600;
    assertThat(redis.getExpire(DemandForecast.key(hour))).isPositive();
  }

  @Test
  void withRedisDownThereIsNoForecastAndNothingFails() {
    var down = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
    down.afterPropertiesSet();
    var template = new StringRedisTemplate(down);
    template.afterPropertiesSet();
    var forecast = forecast(template);
    read(forecast, "x", 3);

    forecast.flush();

    assertThat(forecast.top(10)).isEmpty();
    assertThat(meters.get("inventory.demand.errors").counters()).hasSize(2);
    down.destroy();
  }
}
