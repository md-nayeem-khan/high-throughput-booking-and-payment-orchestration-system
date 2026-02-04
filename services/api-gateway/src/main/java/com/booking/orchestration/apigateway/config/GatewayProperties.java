package com.booking.orchestration.apigateway.config;

import java.time.Duration;
import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Settings of the gateway's own filters; see application.yml for what each one does. */
@Validated
@ConfigurationProperties("gateway")
public record GatewayProperties(
    @Min(0) int trustedProxies,
    @Valid @DefaultValue Cors cors,
    @Valid @NotNull RateLimits rateLimits) {

  public record Cors(@DefaultValue List<String> allowedOrigins) {

    public Cors {
      allowedOrigins = List.copyOf(allowedOrigins);
    }
  }

  public record RateLimits(
      @Valid @NotNull Limit user,
      @Valid @NotNull Limit ip,
      @Valid @NotNull Limit webhook,
      @Valid @NotNull Limit auth,
      @Valid @NotNull Limit partner) {}

  /** A token bucket: bursts up to {@code capacity}, refilled evenly over {@code window}. */
  public record Limit(@Min(1) int capacity, @NotNull @DurationMin(seconds = 1) Duration window) {}
}
