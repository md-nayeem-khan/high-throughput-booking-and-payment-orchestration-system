package com.booking.orchestration.common.health;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.function.UnaryOperator;

/**
 * The container health check. The images are distroless, with no shell and no curl, so the check is
 * Java: {@code java -cp app.jar -Dloader.main=...HealthProbe
 * org.springframework.boot.loader.launch.PropertiesLauncher [port] [path]} exits 0 if the endpoint
 * answers 200 and 1 otherwise. The port defaults to {@code MANAGEMENT_PORT}, then {@code
 * SERVER_PORT}, then 8080, and the path to the liveness probe: a dependency that is down must not
 * get the container restarted.
 */
public final class HealthProbe {

  static final String DEFAULT_PATH = "/actuator/health/liveness";
  private static final int TIMEOUT_MILLIS = 3_000;

  private HealthProbe() {}

  public static void main(String[] args) {
    System.exit(run(args, System::getenv));
  }

  /** The exit code for the arguments and environment of a run. */
  static int run(String[] args, UnaryOperator<String> environment) {
    var port =
        args.length > 0
            ? args[0]
            : firstNonBlank(environment.apply("MANAGEMENT_PORT"), environment.apply("SERVER_PORT"));
    var path = args.length > 1 ? args[1] : DEFAULT_PATH;
    return probe("http://localhost:" + port + path) ? 0 : 1;
  }

  /** Whether the URL answers 200 within a few seconds. */
  static boolean probe(String url) {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
      connection.setConnectTimeout(TIMEOUT_MILLIS);
      connection.setReadTimeout(TIMEOUT_MILLIS);
      return connection.getResponseCode() == 200;
    } catch (IOException | RuntimeException e) {
      return false;
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
    }
  }

  private static String firstNonBlank(String... values) {
    for (var value : values) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return "8080";
  }
}
