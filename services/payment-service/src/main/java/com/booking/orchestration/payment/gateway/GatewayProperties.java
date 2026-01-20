package com.booking.orchestration.payment.gateway;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the gateway client. The defaults are the ones the design asks for: 5 s timeout, 3
 * attempts with exponential backoff, 10 concurrent calls.
 */
@ConfigurationProperties("payment.gateway")
public record GatewayProperties(
    String mode,
    String baseUrl,
    String apiKey,
    String webhookSecret,
    Duration timeout,
    int maxAttempts,
    Duration initialBackoff,
    double backoffMultiplier,
    int maxConcurrentCalls) {

  public GatewayProperties {
    mode = mode == null ? "simulated" : mode;
    timeout = timeout == null ? Duration.ofSeconds(5) : timeout;
    maxAttempts = maxAttempts <= 0 ? 3 : maxAttempts;
    initialBackoff = initialBackoff == null ? Duration.ofMillis(200) : initialBackoff;
    backoffMultiplier = backoffMultiplier <= 0 ? 2.0 : backoffMultiplier;
    maxConcurrentCalls = maxConcurrentCalls <= 0 ? 10 : maxConcurrentCalls;
  }
}
