package com.booking.orchestration.common.config;

import java.io.IOException;
import java.util.Properties;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

/**
 * Adds {@code platform-defaults.properties} as the lowest-priority property source, so that every
 * service gets the same graceful shutdown, probes, metrics and tracing settings without repeating
 * them, and can still change any of them.
 */
public class PlatformDefaults implements EnvironmentPostProcessor, Ordered {

  static final String SOURCE_NAME = "platformDefaults";
  static final String FILE = "platform-defaults.properties";

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication app) {
    if (environment.getPropertySources().contains(SOURCE_NAME)) {
      return;
    }
    try {
      Properties defaults = PropertiesLoaderUtils.loadProperties(new ClassPathResource(FILE));
      environment.getPropertySources().addLast(new PropertiesPropertySource(SOURCE_NAME, defaults));
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read " + FILE, e);
    }
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }
}
