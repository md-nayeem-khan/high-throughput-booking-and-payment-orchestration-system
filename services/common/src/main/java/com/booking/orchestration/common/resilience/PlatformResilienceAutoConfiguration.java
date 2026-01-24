package com.booking.orchestration.common.resilience;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;

/** Makes {@link PlatformResilience} and switches {@link DatabaseRetry} on. */
@AutoConfiguration(
    afterName = {
      "io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration",
      "io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration",
      "io.github.resilience4j.springboot3.bulkhead.autoconfigure.BulkheadAutoConfiguration"
    })
@EnableConfigurationProperties(ResilienceProperties.class)
public class PlatformResilienceAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  PlatformResilience platformResilience(
      ResilienceProperties properties,
      ObjectProvider<CircuitBreakerRegistry> breakers,
      ObjectProvider<RetryRegistry> retries,
      ObjectProvider<ThreadPoolBulkheadRegistry> bulkheads) {
    return new PlatformResilience(
        properties,
        breakers.getIfAvailable(CircuitBreakerRegistry::ofDefaults),
        retries.getIfAvailable(RetryRegistry::ofDefaults),
        bulkheads.getIfAvailable(ThreadPoolBulkheadRegistry::ofDefaults));
  }

  @Bean
  @ConditionalOnBean(PlatformResilience.class)
  @ConditionalOnClass(name = "org.springframework.dao.TransientDataAccessException")
  @ConditionalOnMissingBean
  DatabaseRetryAspect databaseRetryAspect(PlatformResilience resilience) {
    return new DatabaseRetryAspect(resilience);
  }
}
