package com.booking.orchestration.booking.inventory;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.inventory.InventoryClient.ReleaseReason;
import com.booking.orchestration.common.resilience.PlatformResilience;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

class InventoryClientTest {

  private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final String RESERVE = "/api/v1/inventory/item-1/reserve";
  private static final String RELEASE = "/api/v1/inventory/item-1/release";

  private final WireMockServer server =
      new WireMockServer(WireMockConfiguration.options().dynamicPort());
  private InventoryClient client;

  @BeforeEach
  void start() {
    server.start();
    var properties =
        new BookingProperties(
            null,
            new BookingProperties.Inventory(URI.create(server.baseUrl()), Duration.ofSeconds(3)),
            new BookingProperties.Queue(true, Duration.ofMinutes(15)),
            null);
    client =
        new HttpInventoryClient(
            RestClient.builder(), properties, PlatformResilience.withDefaults());
  }

  @AfterEach
  void stop() {
    server.stop();
  }

  @Test
  void reserves() {
    server.stubFor(
        post(RESERVE)
            .willReturn(
                okJson(
                    "{\"unitPrice\":{\"amountMinor\":250,\"currency\":\"USD\"},"
                        + "\"expiresAt\":\"2026-01-01T12:10:00Z\",\"extra\":1}")));

    var hold = client.reserve(ID, "item-1", 2);

    assertThat(hold)
        .isEqualTo(new InventoryClient.Hold(250, "USD", Instant.parse("2026-01-01T12:10:00Z")));
    server.verify(
        postRequestedFor(urlEqualTo(RESERVE))
            .withRequestBody(equalToJson("{\"bookingId\":\"" + ID + "\",\"quantity\":2}")));
  }

  @ParameterizedTest
  @CsvSource({
    "409, SOLD_OUT",
    "404, NOT_FOUND",
    "400, SERVICE_UNAVAILABLE",
    "500, SERVICE_UNAVAILABLE",
    "200, SERVICE_UNAVAILABLE"
  })
  void translatesFailures(int status, ErrorCode expected) {
    server.stubFor(post(RESERVE).willReturn(aResponse().withStatus(status)));

    assertRefused(() -> client.reserve(ID, "item-1", 1), expected);
  }

  @Test
  void givesUpAfterTheTimeout() {
    server.stubFor(post(RESERVE).willReturn(okJson("{}").withFixedDelay(5_000)));

    assertRefused(() -> client.reserve(ID, "item-1", 1), ErrorCode.SERVICE_UNAVAILABLE);
  }

  @Test
  void releases() {
    server.stubFor(post(RELEASE).willReturn(aResponse().withStatus(204)));

    client.release(ID, "item-1", ReleaseReason.EXPIRY);

    server.verify(
        postRequestedFor(urlEqualTo(RELEASE))
            .withRequestBody(equalToJson("{\"bookingId\":\"" + ID + "\",\"reason\":\"EXPIRY\"}")));
  }

  @Test
  void reportsAFailedRelease() {
    server.stubFor(post(RELEASE).willReturn(aResponse().withStatus(500)));

    assertRefused(
        () -> client.release(ID, "item-1", ReleaseReason.EXPIRY), ErrorCode.SERVICE_UNAVAILABLE);
  }

  private static final String ITEM = "/api/v1/inventory/item-1";

  @Test
  void showsAvailabilityWithTheCallersOwnToken() {
    server.stubFor(
        get(urlEqualTo(ITEM)).willReturn(okJson("{\"itemId\":\"item-1\",\"available\":7}")));

    var found = client.availability("item-1", "Bearer abc");

    assertThat(found).isEqualTo(new InventoryClient.Availability(7, false));
    server.verify(
        getRequestedFor(urlEqualTo(ITEM)).withHeader("Authorization", equalTo("Bearer abc")));
  }

  @Test
  void saysWhenInventoryAnsweredFromItsCache() {
    server.stubFor(
        get(urlEqualTo(ITEM))
            .willReturn(okJson("{\"available\":3}").withHeader("X-Cache", "stale")));

    assertThat(client.availability("item-1", null))
        .isEqualTo(new InventoryClient.Availability(3, true));
    server.verify(getRequestedFor(urlEqualTo(ITEM)).withoutHeader("Authorization"));
  }

  @ParameterizedTest
  @CsvSource({"404, NOT_FOUND", "401, SERVICE_UNAVAILABLE", "500, SERVICE_UNAVAILABLE"})
  void translatesAvailabilityFailures(int status, ErrorCode expected) {
    server.stubFor(get(urlEqualTo(ITEM)).willReturn(aResponse().withStatus(status)));

    assertRefused(() -> client.availability("item-1", "Bearer abc"), expected);
  }

  @Test
  void anEmptyAvailabilityAnswerIsNoAnswer() {
    server.stubFor(get(urlEqualTo(ITEM)).willReturn(aResponse().withStatus(200)));

    assertRefused(() -> client.availability("item-1", null), ErrorCode.SERVICE_UNAVAILABLE);
  }

  @Test
  void theStubSellsEverythingExceptSoldOut() {
    var clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    var stub = new StubInventoryClient(clock);

    assertThat(stub.reserve(ID, "anything", 1).expiresAt())
        .isEqualTo(Instant.parse("2026-01-01T12:10:00Z"));
    assertRefused(() -> stub.reserve(ID, "sold-out", 1), ErrorCode.SOLD_OUT);
    stub.release(ID, "anything", ReleaseReason.USER_CANCELLED);
    assertThat(stub.availability("anything", null).available()).isPositive();
    assertThat(stub.availability("sold-out", null).available()).isZero();
  }

  private static void assertRefused(Runnable call, ErrorCode code) {
    var refusal = catchThrowableOfType(call::run, BookingException.class);
    assertThat(refusal.getCode()).isEqualTo(code);
  }

  @Test
  void stopsCallingInventoryOnceItKeepsFailing() {
    server.stubFor(post(RESERVE).willReturn(aResponse().withStatus(500)));

    for (var i = 0; i < 5; i++) {
      assertThat(
              catchThrowableOfType(() -> client.reserve(ID, "item-1", 1), BookingException.class)
                  .getCode())
          .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    }
    var seen = server.getAllServeEvents().size();

    var refused =
        catchThrowableOfType(() -> client.reserve(ID, "item-1", 1), BookingException.class);

    assertThat(refused.getCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
    // The circuit is open: the sixth call never left the service
    assertThat(server.getAllServeEvents()).hasSize(seen);
  }

  @Test
  void refusalsAreAnswersAndNeverOpenTheCircuit() {
    server.stubFor(post(RESERVE).willReturn(aResponse().withStatus(409)));

    for (var i = 0; i < 20; i++) {
      assertThat(
              catchThrowableOfType(() -> client.reserve(ID, "item-1", 1), BookingException.class)
                  .getCode())
          .isEqualTo(ErrorCode.SOLD_OUT);
    }

    assertThat(server.getAllServeEvents()).hasSize(20);
  }
}
