package com.booking.orchestration.inventory.config;

import java.time.Clock;
import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.retry.support.RetryTemplate;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

@Configuration
@EnableConfigurationProperties(InventoryProperties.class)
class AppConfig {

  private static final int MAX_ATTEMPTS = 5;
  private static final Duration FIRST_BACKOFF = Duration.ofMillis(50);
  private static final Duration MAX_BACKOFF = Duration.ofSeconds(1);

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /** Repeats a change that lost a version race, after a growing and randomized pause. */
  @Bean
  RetryTemplate conflictRetry() {
    return RetryTemplate.builder()
        .maxAttempts(MAX_ATTEMPTS)
        .exponentialBackoff(FIRST_BACKOFF.toMillis(), 2, MAX_BACKOFF.toMillis(), true)
        .retryOn(OptimisticLockingFailureException.class)
        .build();
  }

  @Bean
  OpenAPI openApi() {
    var bearer =
        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT");
    return new OpenAPI()
        .info(new Info().title("Inventory Service API").version("v1"))
        .components(new Components().addSecuritySchemes("bearer", bearer))
        .addSecurityItem(new SecurityRequirement().addList("bearer"));
  }
}
