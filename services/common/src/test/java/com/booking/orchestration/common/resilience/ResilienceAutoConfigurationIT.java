package com.booking.orchestration.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;

import com.booking.orchestration.common.CommonTestApplication;
import com.booking.orchestration.common.testapp.FlakyDao;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest(classes = CommonTestApplication.class)
class ResilienceAutoConfigurationIT {

  @Autowired PlatformResilience resilience;
  @Autowired MeterRegistry meters;

  @Autowired(required = false)
  DatabaseRetryAspect aspect;

  @Autowired FlakyDao dao;

  @Test
  void isConfiguredByTheStarter() {
    assertThat(resilience.settings("kafka").maxAttempts()).isEqualTo(5);
    assertThat(aspect).isNotNull();
  }

  @Test
  void aSpringBeanIsRetriedThroughTheProxy() {
    dao.reset(2);

    assertThat(dao.load()).isEqualTo("loaded");
    assertThat(dao.calls()).isEqualTo(3);
  }

  @Test
  void giveUpAfterThreeTries() {
    dao.reset(100);

    assertThatThrownBy(dao::load).isInstanceOf(CannotAcquireLockException.class);
    assertThat(dao.calls()).isEqualTo(3);
  }

  @Test
  void everythingItMakesShowsUpAsMetrics() {
    resilience.circuitBreaker("inventory", null);
    resilience.retry("database", failure -> true);
    resilience.bulkhead("inventory");

    assertThat(meters.find("resilience4j.circuitbreaker.state").tag("name", "inventory").gauges())
        .isNotEmpty();
    assertThat(meters.find("resilience4j.retry.calls").tag("name", "database").meters())
        .isNotEmpty();
    assertThat(
            meters.find("resilience4j.bulkhead.queue.capacity").tag("name", "inventory").gauges())
        .isNotEmpty();
  }
}
