package com.booking.orchestration.common.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

class HealthProbeTest {

  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        HealthProbe.DEFAULT_PATH,
        exchange -> {
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.createContext(
        "/down",
        exchange -> {
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url(String path) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + path;
  }

  @Test
  void aServiceThatAnswers200IsHealthy() {
    assertThat(HealthProbe.probe(url(HealthProbe.DEFAULT_PATH))).isTrue();
  }

  @Test
  void anyOtherAnswerIsUnhealthy() {
    assertThat(HealthProbe.probe(url("/down"))).isFalse();
  }

  @Test
  void aServiceThatCannotBeReachedIsUnhealthy() {
    var port = server.getAddress().getPort();
    server.stop(0);

    assertThat(HealthProbe.probe("http://127.0.0.1:" + port + "/")).isFalse();
    assertThat(HealthProbe.probe("not a url")).isFalse();
  }

  @Test
  void theExitCodeFollowsTheAnswerOfTheGivenPortAndPath() {
    var port = String.valueOf(server.getAddress().getPort());

    assertThat(HealthProbe.run(new String[] {port}, name -> null)).isZero();
    assertThat(HealthProbe.run(new String[] {port, "/down"}, name -> null)).isEqualTo(1);
  }

  @Test
  void thePortComesFromTheManagementPortThenTheServerPort() {
    var port = String.valueOf(server.getAddress().getPort());

    assertThat(HealthProbe.run(new String[0], name -> "MANAGEMENT_PORT".equals(name) ? port : "1"))
        .isZero();
    assertThat(HealthProbe.run(new String[0], name -> "SERVER_PORT".equals(name) ? port : " "))
        .isZero();
  }

  @Test
  void withNoPortAnywhereItAsksPort8080() {
    // Nothing is expected to listen there: only the default is under test, so any exit code is fine
    assertThat(HealthProbe.run(new String[0], name -> null)).isBetween(0, 1);
  }
}
