package com.booking.orchestration.common.idempotency;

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
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Switches {@link Idempotent} on when there is a Redis, unless {@code
 * platform.redis.enabled=false}.
 */
@AutoConfiguration(after = {RedisAutoConfiguration.class, JacksonAutoConfiguration.class})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({StringRedisTemplate.class, org.aspectj.lang.ProceedingJoinPoint.class})
@ConditionalOnProperty(name = "platform.redis.enabled", matchIfMissing = true)
@EnableConfigurationProperties(IdempotencyProperties.class)
public class PlatformIdempotencyAutoConfiguration {

  @Bean
  @ConditionalOnBean(StringRedisTemplate.class)
  @ConditionalOnMissingBean
  IdempotencyService idempotencyService(
      StringRedisTemplate redis,
      ObjectMapper json,
      IdempotencyProperties properties,
      MeterRegistry meters) {
    return new IdempotencyService(redis, json, properties, meters);
  }

  @Bean
  @ConditionalOnBean(IdempotencyService.class)
  @ConditionalOnMissingBean
  IdempotencyAspect idempotencyAspect(IdempotencyService service, ObjectMapper json) {
    return new IdempotencyAspect(service, json);
  }
}
