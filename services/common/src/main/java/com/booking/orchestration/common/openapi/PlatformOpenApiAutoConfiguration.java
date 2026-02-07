package com.booking.orchestration.common.openapi;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/** The shared parts of every service's OpenAPI document, for services that use springdoc. */
@AutoConfiguration
@ConditionalOnClass(OpenApiCustomizer.class)
@EnableConfigurationProperties(OpenApiProperties.class)
public class PlatformOpenApiAutoConfiguration {

  @Bean
  OpenApiCustomizer platformOpenApiCustomizer(OpenApiProperties properties) {
    return new PlatformOpenApiCustomizer(properties);
  }
}
