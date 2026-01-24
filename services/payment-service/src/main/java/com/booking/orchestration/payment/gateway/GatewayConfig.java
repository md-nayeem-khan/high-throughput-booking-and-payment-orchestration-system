package com.booking.orchestration.payment.gateway;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;

/** The gateway the service uses is the chosen provider behind the resilience decorator. */
@Configuration
@EnableConfigurationProperties(GatewayProperties.class)
class GatewayConfig {

  @Bean(destroyMethod = "close")
  @Primary
  ResilientPaymentGateway resilientPaymentGateway(
      @Qualifier("providerGateway") PaymentGateway provider,
      GatewayProperties properties,
      CircuitBreakerRegistry breakers,
      RetryRegistry retries,
      ThreadPoolBulkheadRegistry bulkheads) {
    return new ResilientPaymentGateway(provider, properties, breakers, retries, bulkheads);
  }
}
