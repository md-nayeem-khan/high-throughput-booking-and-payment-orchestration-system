package com.booking.orchestration.orchestration.client;

import java.io.IOException;

import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * Serves the stubs of another service on a local port. The stubs are the WireMock mappings that
 * Spring Cloud Contract generated from that service's contracts and packed into its stubs jar (a
 * test dependency of this module).
 */
final class ContractStubs {

  private ContractStubs() {}

  /** Starts a server with the stubs of `artifact`; the caller stops it. */
  static WireMockServer serve(String artifact) {
    try {
      var found =
          new PathMatchingResourcePatternResolver()
              .getResources(
                  "classpath*:META-INF/com.booking.orchestration/"
                      + artifact
                      + "/*/mappings/**/*.json");
      if (found.length == 0) {
        throw new IllegalStateException(
            "No stubs of " + artifact + " on the classpath: build it with ./mvnw install first");
      }
      var url = found[0].getURL().toString();
      var root = url.substring(url.indexOf("META-INF/"), url.indexOf("/mappings/"));
      var server =
          new WireMockServer(
              WireMockConfiguration.options().dynamicPort().usingFilesUnderClasspath(root));
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
