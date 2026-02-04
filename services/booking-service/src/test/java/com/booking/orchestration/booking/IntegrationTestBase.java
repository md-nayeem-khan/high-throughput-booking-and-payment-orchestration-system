package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * The whole service on a real Postgres, with stand-ins for the identity provider, inventory and
 * payments.
 */
@SpringBootTest(
    properties = {
      "booking.expiry.interval=PT1H",
      "booking.queue.interval=PT1H",
      "booking.queue.enabled=false"
    })
@AutoConfigureMockMvc
abstract class IntegrationTestBase {

  // Started once and shared, so the cached application context stays valid across test classes
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
  static final TestIdentityProvider IDP = new TestIdentityProvider();
  static final WireMockServer INVENTORY =
      new WireMockServer(WireMockConfiguration.options().dynamicPort());
  static final WireMockServer PAYMENT =
      new WireMockServer(WireMockConfiguration.options().dynamicPort());

  static {
    POSTGRES.start();
    IDP.start();
    INVENTORY.start();
    PAYMENT.start();
  }

  @ServiceConnection
  static PostgreSQLContainer<?> postgres() {
    return POSTGRES;
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", IDP::jwksUri);
    registry.add("JWT_ISSUER", () -> TestIdentityProvider.ISSUER);
    registry.add("booking.inventory.base-url", INVENTORY::baseUrl);
    registry.add("booking.payment.base-url", PAYMENT::baseUrl);
  }

  @Autowired MockMvc http;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;

  /** A user of its own for each test, so that tests do not see each other's bookings. */
  final String user = "user-" + UUID.randomUUID();

  @BeforeEach
  void resetInventory() {
    INVENTORY.resetAll();
    stubReserve(Instant.now().plusSeconds(600));
    INVENTORY.stubFor(post(urlPathMatching(".*/release")).willReturn(aResponse().withStatus(204)));
    PAYMENT.resetAll();
  }

  static void stubReserve(Instant expiresAt) {
    INVENTORY.stubFor(
        post(urlPathMatching(".*/reserve"))
            .willReturn(
                okJson(
                    "{\"unitPrice\":{\"amountMinor\":250,\"currency\":\"USD\"},"
                        + "\"expiresAt\":\""
                        + expiresAt
                        + "\"}")));
  }

  ResultActions perform(MockHttpServletRequestBuilder request) throws Exception {
    return http.perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor(user)));
  }

  ResultActions create(String key, String itemId, int quantity) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/v1/bookings")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"itemId\":\"" + itemId + "\",\"quantity\":" + quantity + "}"));
  }

  ResultActions cancel(String key, UUID id) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/v1/bookings/{id}/cancel", id)
            .header("Idempotency-Key", key));
  }

  ResultActions fetch(UUID id) throws Exception {
    return perform(get("/api/v1/bookings/{id}", id));
  }

  /** Creates a booking that must succeed, and returns its id. */
  UUID book(String itemId) throws Exception {
    var body = body(create(UUID.randomUUID().toString(), itemId, 1));
    return UUID.fromString(body.path("bookingId").asText());
  }

  JsonNode body(ResultActions result) throws Exception {
    return json.readTree(result.andReturn().getResponse().getContentAsString());
  }
}
