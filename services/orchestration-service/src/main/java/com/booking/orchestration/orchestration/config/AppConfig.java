package com.booking.orchestration.orchestration.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;

@Configuration
@EnableScheduling
@EnableConfigurationProperties(SagaProperties.class)
class AppConfig {

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /** Where sagas run. A full queue is not a loss: the recovery sweep finds the saga later. */
  @Bean(name = "sagaExecutor")
  ThreadPoolTaskExecutor sagaExecutor() {
    var executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(8);
    executor.setMaxPoolSize(8);
    executor.setQueueCapacity(200);
    executor.setThreadNamePrefix("saga-");
    executor.setWaitForTasksToCompleteOnShutdown(true);
    executor.setAwaitTerminationSeconds(30);
    return executor;
  }

  @Bean
  OpenAPI openApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("Orchestration Service API")
                .version("v1")
                .description(
                    "Internal: starts and shows payment sagas; not routed by the gateway."));
  }
}
