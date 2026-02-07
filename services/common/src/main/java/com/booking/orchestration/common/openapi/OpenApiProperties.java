package com.booking.orchestration.common.openapi;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * What every service's OpenAPI document says beyond its controllers.
 *
 * @param servers where the API can be called, first the one the document is for: the ZAP API scan
 *     and "Try it out" use the first. Empty: springdoc's default, the address it was asked at.
 */
@ConfigurationProperties("platform.openapi")
public record OpenApiProperties(List<Server> servers) {

  public OpenApiProperties {
    servers = servers == null ? List.of() : List.copyOf(servers);
  }

  public record Server(String url, String description) {}
}
