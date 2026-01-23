package com.booking.orchestration.common.cache;

import java.time.Duration;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;

/** One Redis for all the tests of the module, started on first use. */
public final class RedisContainer {

  public static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

  static {
    REDIS.start();
  }

  private RedisContainer() {}

  public static String host() {
    return REDIS.getHost();
  }

  public static int port() {
    return REDIS.getMappedPort(6379);
  }

  /** A client of the container, or of a port nobody listens on if {@code reachable} is false. */
  public static LettuceConnectionFactory connections(boolean reachable) {
    var configuration = new RedisStandaloneConfiguration(host(), reachable ? port() : 1);
    var client =
        LettuceClientConfiguration.builder()
            .commandTimeout(reachable ? Duration.ofSeconds(5) : Duration.ofMillis(300))
            .build();
    var factory = new LettuceConnectionFactory(configuration, client);
    factory.afterPropertiesSet();
    return factory;
  }

  public static StringRedisTemplate template(LettuceConnectionFactory factory) {
    var template = new StringRedisTemplate(factory);
    template.afterPropertiesSet();
    return template;
  }
}
