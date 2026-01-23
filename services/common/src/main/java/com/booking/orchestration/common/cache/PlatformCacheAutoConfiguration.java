package com.booking.orchestration.common.cache;

import java.util.List;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The cache support of the servlet services. With {@code platform.redis.enabled=false} (or no Redis
 * connection) the caches keep to the memory of the instance.
 */
@AutoConfiguration(after = {RedisAutoConfiguration.class, JacksonAutoConfiguration.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(StringRedisTemplate.class)
@EnableConfigurationProperties(CacheProperties.class)
public class PlatformCacheAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  TieredCaches tieredCaches(
      CacheProperties properties,
      ObjectMapper json,
      MeterRegistry meters,
      org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> redis,
      org.springframework.core.env.Environment environment) {
    var useRedis = environment.getProperty("platform.redis.enabled", Boolean.class, true);
    return new TieredCaches(properties, useRedis ? redis.getIfAvailable() : null, json, meters);
  }

  /** Delivers the other instances' invalidations; there is nothing to listen to without Redis. */
  @Bean
  @ConditionalOnBean(RedisConnectionFactory.class)
  @ConditionalOnProperty(name = "platform.redis.enabled", matchIfMissing = true)
  RedisMessageListenerContainer cacheInvalidationListener(
      RedisConnectionFactory connections, TieredCaches caches) {
    var container = new RedisMessageListenerContainer();
    container.setConnectionFactory(connections);
    var invalidation = caches.invalidation();
    if (invalidation != null) {
      container.addMessageListener(invalidation, new ChannelTopic(invalidation.channel()));
    }
    return container;
  }

  @Bean
  CacheWarmup cacheWarmup(
      List<CacheWarmer> warmers, CacheProperties properties, MeterRegistry meters) {
    return new CacheWarmup(warmers, properties.warmCount(), meters);
  }
}
