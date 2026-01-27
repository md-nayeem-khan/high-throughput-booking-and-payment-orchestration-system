package com.booking.orchestration.apigateway;

import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.stream.Stream;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/**
 * The whole gateway against a real Redis, with stubs for the services and the identity provider.
 * Every test uses its own user and client address, so they do not share rate-limit buckets.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "management.server.port=0",
      "spring.data.redis.timeout=5s",
      "spring.cloud.loadbalancer.health-check.interval=200ms",
      "gateway.trusted-proxies=1",
      "gateway.cors.allowed-origins=https://app.test",
      "gateway.rate-limits.user.capacity=3",
      "gateway.rate-limits.ip.capacity=5",
      "gateway.rate-limits.webhook.capacity=2"
    })
@AutoConfigureObservability(tracing = false)
@Testcontainers
class ApiGatewayIT {

  private static final String BOOKINGS = "/api/v1/bookings";
  private static final String WEBHOOKS = "/api/v1/payment-webhooks";

  @Container
  @ServiceConnection(name = "redis")
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

  private static final TestIdentityProvider IDP = new TestIdentityProvider();
  private static final WireMockServer BOOKING = newService();
  private static final WireMockServer PAYMENT = newService();
  private static final WireMockServer INVENTORY_A = newService();
  private static final WireMockServer INVENTORY_B = newService();

  @Autowired private WebTestClient http;
  @LocalManagementPort private int managementPort;

  private final String user = UUID.randomUUID().toString();
  private final String ip = randomIp();

  @BeforeAll
  static void startStubs() {
    IDP.start();
    Stream.of(BOOKING, PAYMENT, INVENTORY_A, INVENTORY_B)
        .forEach(
            service -> {
              service.start();
              service.stubFor(any(anyUrl()).willReturn(ok()));
            });
  }

  @AfterAll
  static void stopStubs() {
    IDP.stop();
    Stream.of(BOOKING, PAYMENT, INVENTORY_A, INVENTORY_B).forEach(WireMockServer::stop);
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("JWT_JWK_SET_URI", IDP::jwksUri);
    registry.add("JWT_ISSUER", () -> TestIdentityProvider.ISSUER);
    var instances = "spring.cloud.discovery.client.simple.instances.";
    registry.add(instances + "booking-service[0].uri", BOOKING::baseUrl);
    registry.add(instances + "payment-service[0].uri", PAYMENT::baseUrl);
    registry.add(instances + "inventory-service[0].uri", INVENTORY_A::baseUrl);
    registry.add(instances + "inventory-service[1].uri", INVENTORY_B::baseUrl);
    // Nothing listens here
    registry.add(instances + "orchestration-service[0].uri", () -> "http://localhost:1");
  }

  @Test
  void routesAuthenticatedRequestsWithTokenAndRequestId() {
    var path = BOOKINGS + "/" + user;
    BOOKING.stubFor(get(path).willReturn(ok().withHeader("X-Request-Id", "req-1")));
    var token = IDP.tokenFor(user);

    http.get()
        .uri(path)
        .header("X-Forwarded-For", ip)
        .header("X-Request-Id", "req-1")
        .headers(h -> h.setBearerAuth(token))
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("X-Request-Id", "req-1")
        .expectHeader()
        .valueEquals("X-Correlation-Id", "req-1");

    BOOKING.verify(
        getRequestedFor(urlEqualTo(path))
            .withHeader("Authorization", equalTo("Bearer " + token))
            .withHeader("X-Request-Id", equalTo("req-1"))
            .withHeader("X-Correlation-Id", equalTo("req-1")));
  }

  @Test
  void replacesUnusableRequestIds() {
    http.get()
        .uri(BOOKINGS)
        .header("X-Forwarded-For", ip)
        .header("X-Request-Id", "two words")
        .exchange()
        .expectHeader()
        .value("X-Request-Id", id -> assertThat(UUID.fromString(id)).isNotNull());
  }

  @Test
  void rejectsMissingToken() {
    expectProblem(sendGet(BOOKINGS, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED")
        .expectHeader()
        .valueEquals("WWW-Authenticate", "Bearer");
  }

  static Stream<String> invalidTokens() {
    return Stream.of(
        "garbage",
        IDP.forgedTokenFor("mallory"),
        IDP.token(claims -> {}), // no subject
        IDP.token(claims -> claims.subject("mallory").issuer("https://other.test")),
        IDP.token(
            claims ->
                claims
                    .subject("mallory")
                    .expirationTime(Date.from(Instant.now().minusSeconds(120)))));
  }

  @ParameterizedTest
  @MethodSource("invalidTokens")
  void rejectsInvalidTokens(String token) {
    expectProblem(sendGet(BOOKINGS, token), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED")
        .expectHeader()
        .valueEquals("WWW-Authenticate", "Bearer error=\"invalid_token\"");
  }

  @Test
  void limitsEachUser() {
    var token = IDP.tokenFor(user);
    for (int i = 0; i < 3; i++) {
      sendGet(BOOKINGS, token).expectStatus().isOk();
    }

    // One token returns every 20 s
    expectProblem(sendGet(BOOKINGS, token), HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED")
        .expectHeader()
        .value("Retry-After", seconds -> assertThat(Integer.parseInt(seconds)).isBetween(1, 20))
        .expectHeader()
        .value("RateLimit-Reset", s -> assertThat(Integer.parseInt(s)).isBetween(40, 60))
        .expectHeader()
        .valueEquals("RateLimit-Limit", "3")
        .expectHeader()
        .valueEquals("RateLimit-Remaining", "0");
    sendGet(BOOKINGS, IDP.tokenFor("other-" + user)).expectStatus().isOk();
  }

  @Test
  void limitsEachAddressBeforeAuthentication() {
    for (int i = 0; i < 5; i++) {
      sendGet(BOOKINGS, "garbage").expectStatus().isUnauthorized();
    }

    expectProblem(sendGet(BOOKINGS, "garbage"), HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
    // Only the entry added by the trusted proxy counts, not what the client put before it
    http.get()
        .uri(BOOKINGS)
        .header("X-Forwarded-For", "203.0.113.9, " + ip)
        .exchange()
        .expectStatus()
        .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
  }

  @Test
  void acceptsWebhooksWithoutTokenOrKeyInTheirOwnBucket() {
    for (int i = 0; i < 2; i++) {
      sendPost(WEBHOOKS, null, null).expectStatus().isOk();
    }

    expectProblem(sendPost(WEBHOOKS, null, null), HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
    sendGet(BOOKINGS, IDP.tokenFor(user)).expectStatus().isOk();
    PAYMENT.verify(2, postRequestedFor(urlEqualTo(WEBHOOKS)));
  }

  @Test
  void requiresIdempotencyKeyForMutatingRequests() {
    var token = IDP.tokenFor(user);

    expectProblem(
        sendPost(BOOKINGS, token, null), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
    sendPost(BOOKINGS, token, "key-1").expectStatus().isOk();
  }

  @Test
  void answersPreflightsOfAllowedOriginsOnly() {
    preflight("https://app.test")
        .expectStatus()
        .isOk()
        .expectHeader()
        .valueEquals("Access-Control-Allow-Origin", "https://app.test");
    preflight("https://evil.test").expectStatus().isForbidden();
  }

  @Test
  void letsAllowedOriginsReadErrors() {
    http.get()
        .uri(BOOKINGS)
        .header("X-Forwarded-For", ip)
        .header("Origin", "https://app.test")
        .exchange()
        .expectStatus()
        .isUnauthorized()
        .expectHeader()
        .valueEquals("Access-Control-Allow-Origin", "https://app.test");
  }

  @Test
  void balancesAcrossHealthyInstances() {
    var path = "/api/v1/inventory/" + user;
    Awaitility.await()
        .untilAsserted(
            () -> {
              getAsAnyone(path);
              INVENTORY_A.verify(moreThanOrExactly(1), getRequestedFor(urlEqualTo(path)));
              INVENTORY_B.verify(moreThanOrExactly(1), getRequestedFor(urlEqualTo(path)));
            });

    INVENTORY_B.stubFor(get("/actuator/health").willReturn(serviceUnavailable()));

    Awaitility.await()
        .untilAsserted(
            () -> {
              INVENTORY_B.resetRequests();
              for (int i = 0; i < 4; i++) {
                getAsAnyone(path);
              }
              INVENTORY_B.verify(0, getRequestedFor(urlEqualTo(path)));
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"reserve", "confirm", "release"})
  void hidesInternalInventoryCalls(String call) {
    var path = "/api/v1/inventory/" + user + "/" + call;

    expectProblem(sendPost(path, IDP.tokenFor(user), "key-1"), HttpStatus.NOT_FOUND, "NOT_FOUND");

    INVENTORY_A.verify(0, postRequestedFor(urlEqualTo(path)));
    INVENTORY_B.verify(0, postRequestedFor(urlEqualTo(path)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "/some-id", "/some-id/capture"})
  void hidesInternalPaymentCalls(String suffix) {
    var path = "/api/v1/payments" + suffix;

    expectProblem(sendPost(path, IDP.tokenFor(user), "key-1"), HttpStatus.NOT_FOUND, "NOT_FOUND");

    PAYMENT.verify(0, postRequestedFor(urlEqualTo(path)));
  }

  @Test
  void routesInventoryAdministration() {
    sendPost("/api/v1/admin/inventory/" + user + "/capacity", IDP.tokenFor(user), "key-1")
        .expectStatus()
        .isOk(); // the service checks the role
  }

  @Test
  void reportsUnavailableServices() {
    expectProblem(
            sendGet("/api/v1/orchestration/sagas", IDP.tokenFor(user)),
            HttpStatus.SERVICE_UNAVAILABLE,
            "SERVICE_UNAVAILABLE")
        .expectHeader()
        .exists("Retry-After");
  }

  @Test
  void reportsUnknownPaths() {
    expectProblem(sendGet("/api/v1/nope", IDP.tokenFor(user)), HttpStatus.NOT_FOUND, "NOT_FOUND");
  }

  @Test
  void servesHealthAndMetricsOnTheManagementPortOnly() {
    var management =
        WebTestClient.bindToServer().baseUrl("http://localhost:" + managementPort).build();
    sendGet(BOOKINGS, IDP.tokenFor(user)).expectStatus().isOk();

    for (var path : new String[] {"", "/liveness", "/readiness"}) {
      management
          .get()
          .uri("/actuator/health" + path)
          .exchange()
          .expectStatus()
          .isOk()
          .expectBody()
          .jsonPath("$.status")
          .isEqualTo("UP");
    }
    management
        .get()
        .uri("/actuator/prometheus")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody(String.class)
        .value(body -> assertThat(body).contains("gateway_rate_limit_requests_total"));
    sendGet("/actuator/prometheus", null).expectStatus().isUnauthorized();
    sendGet("/actuator/prometheus", IDP.tokenFor(user)).expectStatus().isNotFound();
  }

  private ResponseSpec sendGet(String path, String token) {
    return http.get()
        .uri(path)
        .header("X-Forwarded-For", ip)
        .headers(
            h -> {
              if (token != null) {
                h.setBearerAuth(token);
              }
            })
        .exchange();
  }

  private void getAsAnyone(String path) {
    http.get()
        .uri(path)
        .header("X-Forwarded-For", randomIp())
        .headers(h -> h.setBearerAuth(IDP.tokenFor(UUID.randomUUID().toString())))
        .exchange()
        .expectStatus()
        .isOk();
  }

  private ResponseSpec sendPost(String path, String token, String idempotencyKey) {
    return http.post()
        .uri(path)
        .header("X-Forwarded-For", ip)
        .headers(
            h -> {
              if (token != null) {
                h.setBearerAuth(token);
              }
              if (idempotencyKey != null) {
                h.set("Idempotency-Key", idempotencyKey);
              }
            })
        .exchange();
  }

  private ResponseSpec preflight(String origin) {
    return http.options()
        .uri(BOOKINGS)
        .header("Origin", origin)
        .header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "Authorization, Idempotency-Key")
        .exchange();
  }

  private static ResponseSpec expectProblem(ResponseSpec response, HttpStatus status, String code) {
    response
        .expectStatus()
        .isEqualTo(status)
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.code")
        .isEqualTo(code)
        .jsonPath("$.status")
        .isEqualTo(status.value())
        .jsonPath("$.requestId")
        .isNotEmpty()
        .jsonPath("$.instance")
        .isNotEmpty();
    return response;
  }

  private static WireMockServer newService() {
    return new WireMockServer(WireMockConfiguration.options().dynamicPort());
  }

  private static String randomIp() {
    var id = UUID.randomUUID().getLeastSignificantBits();
    return "10." + (id & 255) + "." + (id >> 8 & 255) + "." + (id >> 16 & 255);
  }
}
