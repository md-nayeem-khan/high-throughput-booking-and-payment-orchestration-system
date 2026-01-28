package com.booking.orchestration.common.events;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * For a service that sets {@code platform.events.consumer.enabled}: every {@code @KafkaListener}
 * reads Avro, and a record that fails is retried and then dead-lettered. It runs before Spring
 * Boot's Kafka configuration so that the container factory below is the default one.
 */
@AutoConfiguration(before = KafkaAutoConfiguration.class)
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnProperty(name = "platform.events.consumer.enabled", havingValue = "true")
@EnableConfigurationProperties({EventProperties.class, KafkaProperties.class})
public class PlatformEventConsumerAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean
  EventConsumerSupport eventConsumerSupport(
      KafkaProperties kafka,
      ObjectProvider<KafkaConnectionDetails> connection,
      EventProperties events) {
    return new EventConsumerSupport(kafka, connection.getIfAvailable(), events);
  }

  @Bean(name = "kafkaListenerContainerFactory")
  ConcurrentKafkaListenerContainerFactory<String, Object> kafkaListenerContainerFactory(
      EventConsumerSupport support) {
    return support.factory();
  }
}
