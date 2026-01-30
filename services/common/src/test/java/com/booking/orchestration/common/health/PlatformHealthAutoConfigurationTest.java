package com.booking.orchestration.common.health;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.KafkaAdmin;

class PlatformHealthAutoConfigurationTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(PlatformHealthAutoConfiguration.class))
          .withBean(KafkaAdmin.class, () -> new KafkaAdmin(java.util.Map.of()));

  @Test
  void theKafkaIndicatorIsOptIn() {
    runner.run(context -> assertThat(context).doesNotHaveBean("kafkaHealthIndicator"));
  }

  @Test
  void theKafkaIndicatorIsThereWhenSwitchedOn() {
    runner
        .withPropertyValues("platform.health.kafka.enabled=true")
        .run(context -> assertThat(context).hasBean("kafkaHealthIndicator"));
  }
}
