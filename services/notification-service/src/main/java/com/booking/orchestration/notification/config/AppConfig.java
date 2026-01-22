package com.booking.orchestration.notification.config;

import java.time.Clock;

import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.backoff.ExponentialBackOff;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(NotificationProperties.class)
class AppConfig {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /**
   * A message that fails in the listener is tried again 3 times (1 s, 5 s, 25 s), then published to
   * `<topic>.DLT` and committed, so that one bad message does not stop the partition. Messages that
   * can never work (unreadable, unknown type) go to the DLT at once.
   */
  @Bean
  CommonErrorHandler errorHandler(KafkaOperations<Object, Object> kafka) {
    var recoverer =
        new DeadLetterPublishingRecoverer(
            kafka, (record, e) -> new TopicPartition(record.topic() + ".DLT", -1));
    var backoff = new ExponentialBackOff(1_000, 5);
    backoff.setMaxAttempts(3);
    var handler = new DefaultErrorHandler(recoverer, backoff);
    handler.addNotRetryableExceptions(IllegalArgumentException.class);
    return handler;
  }

  @Bean
  OpenAPI openApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("Notification Service API")
                .version("v1")
                .description("The history of the notifications sent; internal."));
  }
}
