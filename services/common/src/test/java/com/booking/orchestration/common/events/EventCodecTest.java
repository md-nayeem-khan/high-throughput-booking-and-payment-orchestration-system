package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.apache.avro.specific.SpecificRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.booking.orchestration.events.BookingCancelled;
import com.booking.orchestration.events.BookingConfirmed;
import com.booking.orchestration.events.BookingCreated;
import com.booking.orchestration.events.InventoryReleased;
import com.booking.orchestration.events.InventoryReserved;
import com.booking.orchestration.events.NotificationRequested;
import com.booking.orchestration.events.PaymentAuthorized;
import com.booking.orchestration.events.PaymentCaptured;
import com.booking.orchestration.events.PaymentRefunded;

class EventCodecTest {

  private static final Instant AT = Instant.parse("2026-01-28T12:00:00.123Z");

  static java.util.stream.Stream<SpecificRecord> allEvents() {
    return java.util.stream.Stream.of(
        BookingCreated.newBuilder()
            .setEventId("e1")
            .setOccurredAt(AT)
            .setBookingId("b")
            .setUserId("u")
            .setItemId("i")
            .setQuantity(2)
            .setStatus("PENDING_PAYMENT")
            .setAmountMinor(100L)
            .setCurrency("USD")
            .setExpiresAt(AT)
            .build(),
        BookingConfirmed.newBuilder()
            .setEventId("e2")
            .setOccurredAt(AT)
            .setBookingId("b")
            .setUserId("u")
            .setItemId("i")
            .setQuantity(2)
            .setAmountMinor(100L)
            .setCurrency("USD")
            .build(),
        BookingCancelled.newBuilder()
            .setEventId("e3")
            .setOccurredAt(AT)
            .setBookingId("b")
            .setUserId("u")
            .setItemId("i")
            .setQuantity(2)
            .setStatus("EXPIRED")
            .setReason("TIMEOUT")
            .build(),
        PaymentAuthorized.newBuilder()
            .setEventId("e4")
            .setOccurredAt(AT)
            .setPaymentId("p")
            .setBookingId("b")
            .setUserId("u")
            .setAmountMinor(100)
            .setCurrency("USD")
            .build(),
        PaymentCaptured.newBuilder()
            .setEventId("e5")
            .setOccurredAt(AT)
            .setPaymentId("p")
            .setBookingId("b")
            .setUserId("u")
            .setAmountMinor(100)
            .setCurrency("USD")
            .build(),
        PaymentRefunded.newBuilder()
            .setEventId("e6")
            .setOccurredAt(AT)
            .setPaymentId("p")
            .setBookingId("b")
            .setUserId("u")
            .setAmountMinor(100)
            .setCurrency("USD")
            .build(),
        InventoryReserved.newBuilder()
            .setEventId("e7")
            .setOccurredAt(AT)
            .setBookingId("b")
            .setItemId("i")
            .setQuantity(2)
            .setExpiresAt(AT)
            .build(),
        InventoryReleased.newBuilder()
            .setEventId("e8")
            .setOccurredAt(AT)
            .setBookingId("b")
            .setItemId("i")
            .setQuantity(2)
            .setReason("EXPIRED:EXPIRY")
            .build(),
        NotificationRequested.newBuilder()
            .setEventId("e9")
            .setOccurredAt(AT)
            .setNotificationType("BookingConfirmed")
            .setSagaId("s")
            .setBookingId("b")
            .setUserId("u")
            .build());
  }

  @ParameterizedTest
  @MethodSource("allEvents")
  void everyEventSurvivesTheOutboxAsJson(SpecificRecord event) {
    var json = EventCodec.toJson(event);

    var back = EventCodec.fromJson(EventCodec.typeOf(event), json);

    assertThat(back).isEqualTo(event);
    assertThat(EventCodec.typeOf(event)).startsWith("com.booking.orchestration.events.");
  }

  @org.junit.jupiter.api.Test
  void aTypeOutsideTheEventsPackageIsRefused() {
    assertThatThrownBy(() -> EventCodec.fromJson("java.lang.Runtime", "{}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> EventCodec.fromJson(null, "{}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> EventCodec.fromJson("com.booking.orchestration.events.Nope", "{}"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aRequiredFieldCannotBeLeftOut() {
    assertThatThrownBy(() -> BookingConfirmed.newBuilder().setEventId("e").build())
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void theDeadLetterTopicIsNamedAfterItsTopic() {
    assertThat(EventTopics.deadLetterOf(EventTopics.BOOKING)).isEqualTo("booking-events.DLT");
  }

  @Test
  void aPayloadThatDoesNotMatchTheSchemaCannotBeDecoded() {
    assertThatThrownBy(
            () ->
                EventCodec.fromJson(
                    "com.booking.orchestration.events.InventoryReserved", "{\"nope\":1}"))
        .isInstanceOf(org.apache.avro.AvroTypeException.class);
  }
}
