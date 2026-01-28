package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import com.booking.orchestration.common.resilience.PlatformResilience;

class PlatformEventsAutoConfigurationTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  KafkaAutoConfiguration.class,
                  PlatformEventsAutoConfiguration.class,
                  PlatformEventConsumerAutoConfiguration.class))
          .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
          .withBean(PlatformResilience.class, PlatformResilience::withDefaults)
          .withPropertyValues("platform.events.schema-registry-url=mock://autoconfig");

  @Test
  void aServiceWithoutTheSwitchesGetsNothing() {
    runner.run(
        context ->
            assertThat(context)
                .doesNotHaveBean(EventOutbox.class)
                .doesNotHaveBean(EventOutboxRelay.class)
                .doesNotHaveBean(EventConsumerSupport.class));
  }

  @Test
  void aServiceWithAnOutboxGetsTheOutboxAndItsRelay() {
    runner
        .withPropertyValues(
            "platform.events.outbox.enabled=true", "platform.events.outbox.interval=PT1H")
        .run(
            context ->
                assertThat(context)
                    .hasSingleBean(EventOutbox.class)
                    .hasSingleBean(EventOutboxRelay.class));
  }

  @Test
  void aServiceThatListensGetsTheAvroContainerFactoryAsItsDefault() {
    runner
        .withPropertyValues("platform.events.consumer.enabled=true")
        .run(
            context ->
                assertThat(context)
                    .hasSingleBean(EventConsumerSupport.class)
                    .hasBean("kafkaListenerContainerFactory"));
  }
}
