package com.booking.orchestration.orchestration.client;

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

import com.booking.orchestration.orchestration.config.SagaProperties;
import com.github.tomakehurst.wiremock.WireMockServer;

/**
 * Consumer-driven contract tests: the saga's clients against the stubs of the services they call.
 * The stubs are generated from those services' contracts (their `src/test/resources/contracts`), so
 * a service that changes an answer breaks its own build before it breaks the saga.
 */
class ContractClientsTest {

  private static final UUID BOOKING = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000001");
  private static final UUID OTHER_BOOKING = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000002");
  private static final UUID KNOWN_BOOKING = UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b1");
  private static final UUID UNKNOWN_BOOKING =
      UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b2");

  private static WireMockServer inventoryStubs;
  private static WireMockServer bookingStubs;
  private static WireMockServer paymentStubs;

  @BeforeAll
  static void serveStubs() {
    inventoryStubs = ContractStubs.serve("inventory-service");
    bookingStubs = ContractStubs.serve("booking-service");
    paymentStubs = ContractStubs.serve("payment-service");
  }

  @AfterAll
  static void stopStubs() {
    inventoryStubs.stop();
    bookingStubs.stop();
    paymentStubs.stop();
  }

  private InventoryClient inventory;
  private BookingClient booking;
  private PaymentClient payment;

  @BeforeEach
  void clients() {
    var properties =
        new SagaProperties(
            Duration.ofSeconds(5),
            0,
            0,
            null,
            0,
            null,
            0,
            new SagaProperties.Services(
                URI.create(bookingStubs.baseUrl()),
                URI.create(inventoryStubs.baseUrl()),
                URI.create(paymentStubs.baseUrl())));
    inventory = new HttpInventoryClient(RestClient.builder(), properties);
    booking = new HttpBookingClient(RestClient.builder(), properties);
    payment = new HttpPaymentClient(RestClient.builder(), properties);
  }

  @Test
  void inventoryConfirmsAndReleasesAHold() {
    assertThatCode(() -> inventory.confirm("item-1", BOOKING)).doesNotThrowAnyException();
    assertThatCode(() -> inventory.release("item-1", BOOKING)).doesNotThrowAnyException();
  }

  @Test
  void inventoryRefusesToSellAHoldThatIsGone() {
    assertThatThrownBy(() -> inventory.confirm("item-1", OTHER_BOOKING))
        .isInstanceOfSatisfying(
            ParticipantRejectedException.class, e -> assertThat(e.status()).isEqualTo(409));
  }

  @Test
  void bookingTellsItsStatusAndItem() {
    var found = booking.find(KNOWN_BOOKING);

    assertThat(found)
        .contains(new BookingClient.Booking(KNOWN_BOOKING, "PENDING_PAYMENT", "item-1"));
  }

  @Test
  void bookingIsNotFoundWhenItIsUnknown() {
    assertThat(booking.find(UNKNOWN_BOOKING)).isEmpty();
  }

  @Test
  void anyOtherRefusalOfTheBookingServiceIsNotMistakenForAnUnknownBooking() {
    var other = UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b9");
    bookingStubs.stubFor(
        com.github.tomakehurst.wiremock.client.WireMock.get(
                com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo(
                    "/api/v1/internal/bookings/" + other))
            .willReturn(
                com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(409)));

    assertThatThrownBy(() -> booking.find(other)).isInstanceOf(ParticipantRejectedException.class);
  }

  @Test
  void bookingConfirmsAndExpires() {
    assertThatCode(() -> booking.confirm(KNOWN_BOOKING)).doesNotThrowAnyException();
    assertThatCode(() -> booking.expire(KNOWN_BOOKING)).doesNotThrowAnyException();
  }

  @Test
  void paymentListsWhatWasCapturedFromTheOldest() {
    var captured = payment.capturedAfter(Duration.ofMinutes(2), null, 100);

    assertThat(captured)
        .containsExactly(
            new PaymentClient.CapturedPayment(
                UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000c1"),
                KNOWN_BOOKING,
                25_800,
                "USD",
                Instant.parse("2026-01-29T12:00:00Z")));
  }

  @Test
  void paymentListsWhatWasCapturedAfterACursor() {
    var after =
        new PaymentClient.Position(
            Instant.parse("2026-01-29T12:00:00Z"),
            UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000c1"));

    assertThat(payment.capturedAfter(Duration.ofMinutes(2), after, 100)).isEmpty();
  }
}
