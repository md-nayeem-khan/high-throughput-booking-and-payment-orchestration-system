package com.booking.orchestration.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class PlatformDefaultsTest {

  private final PlatformDefaults defaults = new PlatformDefaults();

  @Test
  void givesEveryServiceGracefulShutdownAndProbes() {
    var environment = new StandardEnvironment();

    defaults.postProcessEnvironment(environment, new SpringApplication());

    assertThat(environment.getProperty("server.shutdown")).isEqualTo("graceful");
    assertThat(environment.getProperty("spring.lifecycle.timeout-per-shutdown-phase"))
        .isEqualTo("30s");
    assertThat(environment.getProperty("management.endpoint.health.probes.enabled"))
        .isEqualTo("true");
    assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
        .isEqualTo("readinessState,db");
    assertThat(environment.getProperty("management.endpoint.health.group.liveness.include"))
        .isEqualTo("livenessState");
    assertThat(environment.getProperty("management.endpoint.health.validate-group-membership"))
        .isEqualTo("false");
  }

  @Test
  void aServiceCanOverrideAnyOfThem() {
    var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "application",
                Map.of("management.endpoint.health.group.readiness.include", "db,kafka")));

    defaults.postProcessEnvironment(environment, new SpringApplication());

    assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
        .isEqualTo("db,kafka");
  }

  @Test
  void runsLastAndOnlyOnce() {
    var environment = new StandardEnvironment();

    defaults.postProcessEnvironment(environment, new SpringApplication());
    defaults.postProcessEnvironment(environment, new SpringApplication());

    assertThat(defaults.getOrder()).isEqualTo(org.springframework.core.Ordered.LOWEST_PRECEDENCE);
    assertThat(
            environment.getPropertySources().stream()
                .filter(source -> source.getName().equals("platformDefaults"))
                .count())
        .isEqualTo(1);
  }
}
