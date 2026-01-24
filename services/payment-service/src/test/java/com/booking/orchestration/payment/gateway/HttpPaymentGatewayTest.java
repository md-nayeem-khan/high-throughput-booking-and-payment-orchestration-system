package com.booking.orchestration.payment.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpServerErrorException;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

class HttpPaymentGatewayTest {

  static WireMockServer server;
  HttpPaymentGateway gateway;

  @BeforeAll
  static void start() {
    server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    server.start();
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  @BeforeEach
  void setUp() {
    server.resetAll();
    gateway =
        new HttpPaymentGateway(
            new GatewayProperties(
                "http",
                server.baseUrl(),
                "key_1",
                "whsec",
                Duration.ofSeconds(20),
                3,
                null,
                2,
                0,
                10),
            Clock.systemUTC());
  }

  @Test
  void authorizesWithTheIdempotencyKeyAndTheApiKey() {
    server.stubFor(
        post(urlEqualTo("/v1/authorizations"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"status\":\"approved\",\"reference\":\"auth_9\"}")));

    var result = gateway.authorize("idem-1", "tok_1", 2500, "USD");

    assertThat(result.outcome()).isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(result.reference()).isEqualTo("auth_9");
    server.verify(
        postRequestedFor(urlEqualTo("/v1/authorizations"))
            .withHeader("Idempotency-Key", equalTo("idem-1"))
            .withHeader("Authorization", equalTo("Bearer key_1")));
  }

  @Test
  void aPaymentRequiredAnswerIsADecline() {
    server.stubFor(post(urlEqualTo("/v1/authorizations")).willReturn(aResponse().withStatus(402)));

    assertThat(gateway.authorize("idem-2", "tok_1", 2500, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.DECLINED);
  }

  @Test
  void aServerErrorIsThrownSoItCanBeRetried() {
    server.stubFor(post(urlEqualTo("/v1/captures")).willReturn(aResponse().withStatus(503)));

    assertThatThrownBy(() -> gateway.capture("idem-3", "auth_9", 2500, "USD"))
        .isInstanceOf(HttpServerErrorException.class);
  }

  @Test
  void anUnclearStatusIsUnknown() {
    server.stubFor(
        post(urlEqualTo("/v1/refunds"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"status\":\"processing\"}")));

    assertThat(gateway.refund("idem-4", "cap_1", 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.UNKNOWN);
  }

  @Test
  void checksTheStatusOfAReference() {
    server.stubFor(
        get(urlEqualTo("/v1/payments/auth_9"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"status\":\"captured\",\"reference\":\"auth_9\"}")));

    assertThat(gateway.status("auth_9").outcome()).isEqualTo(PaymentGateway.Outcome.APPROVED);
  }

  @Test
  void verifiesWebhooksWithTheConfiguredSecret() {
    var t = String.valueOf(java.time.Instant.now().getEpochSecond());
    var header = "t=" + t + ",v1=" + WebhookSignature.sign("whsec", t, "{}");

    assertThat(gateway.verifyWebhook("{}", header)).isTrue();
    assertThat(gateway.verifyWebhook("{\"x\":1}", header)).isFalse();
  }
}
