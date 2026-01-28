package com.booking.orchestration.common.events;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.booking.orchestration.common.resilience.PlatformResilience;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The event plumbing. A service with an outbox table sets {@code platform.events.outbox.enabled}
 * and gets {@link EventOutbox} and the relay that sends it. Listening is set up by {@link
 * PlatformEventConsumerAutoConfiguration}.
 */
@AutoConfiguration(after = {KafkaAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
@ConditionalOnClass(KafkaTemplate.class)
@EnableConfigurationProperties(EventProperties.class)
public class PlatformEventsAutoConfiguration {

  @Configuration(proxyBeanMethods = false)
  @EnableScheduling
  @ConditionalOnProperty(name = "platform.events.outbox.enabled", havingValue = "true")
  static class Outbox {

    @Bean
    @ConditionalOnBean(JdbcTemplate.class)
    @ConditionalOnMissingBean
    EventOutbox eventOutbox(JdbcTemplate jdbc, ObjectProvider<Clock> clock) {
      return new EventOutbox(jdbc, clock.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnBean(EventOutbox.class)
    @ConditionalOnMissingBean
    @SuppressWarnings("deprecation")
    EventOutboxRelay eventOutboxRelay(
        EventOutbox outbox,
        KafkaProperties kafka,
        ObjectProvider<KafkaConnectionDetails> connection,
        EventProperties events,
        PlatformResilience resilience,
        ObjectProvider<MeterRegistry> meters) {
      var producers =
          new DefaultKafkaProducerFactory<String, Object>(
              EventKafka.avroProducer(kafka, connection.getIfAvailable(), events));
      var template = new KafkaTemplate<>(producers);
      template.setObservationEnabled(true);
      return new EventOutboxRelay(
          outbox,
          template,
          resilience,
          meters.getIfAvailable(SimpleMeterRegistry::new),
          events.outbox());
    }
  }
}
