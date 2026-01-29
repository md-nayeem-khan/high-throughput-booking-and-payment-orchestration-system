package com.booking.orchestration.common.jobs;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import io.micrometer.core.instrument.MeterRegistry;

/** The {@link JobMonitor} of every service that has a meter registry. */
@AutoConfiguration(after = CompositeMeterRegistryAutoConfiguration.class)
public class PlatformJobsAutoConfiguration {

  @Bean
  @ConditionalOnBean(MeterRegistry.class)
  @ConditionalOnMissingBean
  JobMonitor jobMonitor(MeterRegistry meters, ObjectProvider<Clock> clock) {
    return new JobMonitor(meters, clock.getIfAvailable(Clock::systemUTC));
  }
}
