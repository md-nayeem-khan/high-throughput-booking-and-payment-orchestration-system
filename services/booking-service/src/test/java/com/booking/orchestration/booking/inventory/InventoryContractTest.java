package com.booking.orchestration.booking.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.inventory.InventoryClient.ReleaseReason;
import com.booking.orchestration.common.resilience.PlatformResilience;
import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * The Booking Service's inventory client against the stubs generated from the Inventory Service's
 * contracts: if the Inventory Service changes what it answers, its own build fails first.
 */
class InventoryContractTest {

  private static final UUID BOOKING = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000001");
  private static final UUID OTHER = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000002");

  private static WireMockServer stubs;

  @BeforeAll
  static void serveStubs() {
    stubs = ContractStubs.serve("inventory-service");
  }

  @AfterAll
  static void stopStubs() {
    stubs.stop();
  }

  private InventoryClient client;

  @BeforeEach
  void client() {
    var properties =
        new BookingProperties(
            null,
            new BookingProperties.Inventory(URI.create(stubs.baseUrl()), Duration.ofSeconds(3)),
            new BookingProperties.Queue(true, Duration.ofMinutes(15)),
            null);
    client =
        new HttpInventoryClient(
            RestClient.builder(), properties, PlatformResilience.withDefaults());
  }

  @Test
  void reservesUnitsAndLearnsThePriceAndTheDeadline() {
    var hold = client.reserve(BOOKING, "item-1", 2);

    assertThat(hold)
        .isEqualTo(new InventoryClient.Hold(12_900, "USD", Instant.parse("2026-01-29T12:10:00Z")));
  }

  @Test
  void aSoldOutItemIsReportedAsSoldOut() {
    assertThatThrownBy(() -> client.reserve(OTHER, "sold-out", 1))
        .isInstanceOfSatisfying(
            BookingException.class, e -> assertThat(e.getCode()).isEqualTo(ErrorCode.SOLD_OUT));
  }

  @Test
  void releasesAHold() {
    assertThatCode(() -> client.release(BOOKING, "item-1", ReleaseReason.COMPENSATION))
        .doesNotThrowAnyException();
  }
}
