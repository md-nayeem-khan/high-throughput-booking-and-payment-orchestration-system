package com.booking.orchestration.orchestration.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.orchestration.config.SagaProperties;

class SagaPropertiesTest {

  @Test
  void hasTheDocumentedDefaults() {
    var p = new SagaProperties(null, 0, 0, null, 0, null, 0, null);

    assertThat(p.stepTimeout()).isEqualTo(Duration.ofSeconds(30));
    assertThat(p.lease()).isEqualTo(Duration.ofSeconds(60));
    assertThat(p.maxStepAttempts()).isEqualTo(3);
    assertThat(p.maxForwardAttempts()).isEqualTo(8);
    assertThat(p.recoveryBatch()).isEqualTo(50);
    assertThat(p.services().payment().toString()).isEqualTo("http://localhost:8003");
  }

  @Test
  void backsOffExponentiallyUpToACap() {
    var p =
        new SagaProperties(null, 0, 0, Duration.ofSeconds(1), 5, Duration.ofMinutes(1), 0, null);

    assertThat(p.backoff(1)).isEqualTo(Duration.ofSeconds(1));
    assertThat(p.backoff(2)).isEqualTo(Duration.ofSeconds(5));
    assertThat(p.backoff(3)).isEqualTo(Duration.ofSeconds(25));
    assertThat(p.backoff(4)).isEqualTo(Duration.ofMinutes(1));
  }
}
