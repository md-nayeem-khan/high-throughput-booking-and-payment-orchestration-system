package com.booking.orchestration.common.vault;

import java.util.Map;

import org.springframework.boot.DefaultPropertiesPropertySource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Turns Vault off unless a service asks for it (SPRING_CLOUD_VAULT_ENABLED=true and
 * SPRING_CONFIG_IMPORT=vault://). It runs before everything else, because Spring Cloud Vault checks
 * at startup for an import; as a default property, any other source overrides it.
 */
public class VaultDefaults implements EnvironmentPostProcessor, Ordered {

  private static final String ENABLED = "spring.cloud.vault.enabled";

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication app) {
    if (environment.containsProperty(ENABLED)) {
      return; // set somewhere, even among the default properties: that wins
    }
    DefaultPropertiesPropertySource.addOrMerge(
        Map.of(ENABLED, "false"), environment.getPropertySources());
  }

  @Override
  public int getOrder() {
    return Ordered.HIGHEST_PRECEDENCE;
  }
}
