package com.booking.orchestration.common.health;

import java.time.Duration;

import org.apache.kafka.clients.admin.Admin;
import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * The "kafka" health indicator, for the services that cannot work without Kafka. It is off unless
 * {@code platform.health.kafka.enabled=true}: a service that merely has the Kafka client on its
 * classpath should not be reported down when the broker is.
 */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@ConditionalOnClass({Admin.class, HealthIndicator.class})
@ConditionalOnProperty(name = "platform.health.kafka.enabled", havingValue = "true")
public class PlatformHealthAutoConfiguration {

  @Bean(name = "kafkaHealthIndicator", destroyMethod = "close")
  @ConditionalOnBean(KafkaAdmin.class)
  @ConditionalOnMissingBean(name = "kafkaHealthIndicator")
  @ConditionalOnEnabledHealthIndicator("kafka")
  KafkaHealthIndicator kafkaHealthIndicator(KafkaAdmin admin) {
    return new KafkaHealthIndicator(
        () -> Admin.create(admin.getConfigurationProperties()), Duration.ofSeconds(3));
  }
}
