package com.booking.orchestration.orchestration.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.orchestration.config.SagaProperties;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

class ParticipantClientsTest {

  static WireMockServer server;

  private final UUID booking = UUID.randomUUID();
  private final UUID payment = UUID.randomUUID();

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
  void reset() {
    server.resetAll();
  }

  private SagaProperties properties() {
    var base = URI.create(server.baseUrl());
    return new SagaProperties(
        Duration.ofSeconds(20),
        0,
        0,
        null,
        0,
        null,
        0,
        new SagaProperties.Services(base, base, base));
  }

  private static String paymentJson(UUID id, String status) {
    return "{\"paymentId\":\"%s\",\"status\":\"%s\"}".formatted(id, status);
  }

  @Test
  void paymentCallsCarryTheIdempotencyKeyAndReturnThePayment() {
    server.stubFor(
        post(urlEqualTo("/api/v1/payments"))
            .willReturn(
                aResponse()
                    .withStatus(201)
                    .withHeader("Content-Type", "application/json")
                    .withBody(paymentJson(payment, "AUTHORIZED"))));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/capture"))
            .willReturn(
                aResponse()
                    .withStatus(202)
                    .withHeader("Content-Type", "application/json")
                    .withBody(paymentJson(payment, "CAPTURING"))));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/void"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(paymentJson(payment, "VOIDED"))));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/refund"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(paymentJson(payment, "REFUNDED"))));
    var client = new HttpPaymentClient(RestClient.builder(), properties());

    assertThat(client.authorize("k-auth", booking, "u1", 2500, "USD", "tok"))
        .isEqualTo(new PaymentClient.Payment(payment, "AUTHORIZED"));
    assertThat(client.capture("k-cap", payment).status()).isEqualTo("CAPTURING");
    assertThat(client.voidAuthorization("k-void", payment).status()).isEqualTo("VOIDED");
    assertThat(client.refund("k-ref", payment).status()).isEqualTo("REFUNDED");
    server.verify(
        postRequestedFor(urlEqualTo("/api/v1/payments"))
            .withHeader("Idempotency-Key", equalTo("k-auth")));
  }

  @Test
  void aNoIsRejectedAndATroubleIsUnavailable() {
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/capture"))
            .willReturn(aResponse().withStatus(409)));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/void"))
            .willReturn(aResponse().withStatus(503)));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments/" + payment + "/refund"))
            .willReturn(aResponse().withStatus(429)));
    server.stubFor(
        post(urlEqualTo("/api/v1/payments")).willReturn(aResponse().withStatus(200).withBody("")));
    var client = new HttpPaymentClient(RestClient.builder(), properties());

    assertThatThrownBy(() -> client.capture("k", payment))
        .isInstanceOfSatisfying(
            ParticipantRejectedException.class, e -> assertThat(e.status()).isEqualTo(409));
    assertThatThrownBy(() -> client.voidAuthorization("k", payment))
        .isInstanceOf(ParticipantUnavailableException.class);
    assertThatThrownBy(() -> client.refund("k", payment))
        .isInstanceOf(ParticipantUnavailableException.class);
    assertThatThrownBy(() -> client.authorize("k", booking, "u1", 1, "USD", "tok"))
        .isInstanceOf(ParticipantUnavailableException.class);
  }

  @Test
  void inventoryAndBookingCalls() {
    server.stubFor(
        post(urlEqualTo("/api/v1/inventory/item-1/confirm"))
            .willReturn(aResponse().withStatus(204)));
    server.stubFor(
        post(urlEqualTo("/api/v1/inventory/item-1/release"))
            .willReturn(aResponse().withStatus(204)));
    server.stubFor(
        post(urlEqualTo("/api/v1/internal/bookings/" + booking + "/confirm"))
            .willReturn(aResponse().withStatus(200)));
    server.stubFor(
        post(urlEqualTo("/api/v1/internal/bookings/" + booking + "/expire"))
            .willReturn(aResponse().withStatus(409)));
    var inventory = new HttpInventoryClient(RestClient.builder(), properties());
    var bookings = new HttpBookingClient(RestClient.builder(), properties());

    inventory.confirm("item-1", booking);
    inventory.release("item-1", booking);
    bookings.confirm(booking);

    assertThatThrownBy(() -> bookings.expire(booking))
        .isInstanceOf(ParticipantRejectedException.class);
    server.verify(postRequestedFor(urlEqualTo("/api/v1/inventory/item-1/release")));
  }
}
