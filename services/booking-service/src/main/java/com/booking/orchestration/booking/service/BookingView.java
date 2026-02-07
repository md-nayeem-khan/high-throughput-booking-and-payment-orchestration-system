package com.booking.orchestration.booking.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.booking.domain.PaymentStatus;
import com.booking.orchestration.booking.domain.StatusReason;
import com.fasterxml.jackson.annotation.JsonInclude;

import io.swagger.v3.oas.annotations.media.Schema;

/** A booking as the API shows it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingView(
    @Schema(example = "0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90") UUID bookingId,
    @Schema(example = "user-7d1e") String userId,
    @Schema(description = "The partner that made the booking, if one did", example = "partner-acme")
        String bookedBy,
    BookingStatus status,
    @Schema(description = "Why the booking ended, when it has") StatusReason statusReason,
    @Schema(example = "concert-2026-front-row") String itemId,
    @Schema(example = "2") int quantity,
    @Schema(description = "Not yet known while QUEUED") Money amount,
    @Schema(
            description = "When the hold ends unless paid for; not yet known while QUEUED",
            example = "2026-08-03T12:10:00Z")
        Instant expiresAt,
    @Schema(example = "2026-08-03T12:00:00Z") Instant createdAt,
    PaymentStatus paymentStatus,
    @Schema(example = "3") int paymentAttemptsRemaining,
    Links links,
    @Schema(description = "Only with ?include=item") Item item,
    @Schema(description = "Parts asked for that could not be included", example = "[\"item\"]")
        List<String> missing) {

  public BookingView {
    missing = missing == null ? null : List.copyOf(missing);
  }

  /** Live availability of the booked item; shown on request, and only if inventory answers. */
  public record Item(@Schema(example = "412") int available, boolean stale) {}

  /** Integer minor units: 25800 USD is 258.00 USD. */
  public record Money(
      @Schema(example = "25800") long amountMinor, @Schema(example = "USD") String currency) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Links(
      @Schema(example = "/api/v1/bookings/0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90") String self,
      @Schema(example = "/api/v1/bookings/0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90/payment")
          String payment) {}

  public static BookingView of(Booking booking) {
    var self = "/api/v1/bookings/" + booking.getId();
    var payable = booking.getStatus() == BookingStatus.PENDING_PAYMENT;
    return new BookingView(
        booking.getId(),
        booking.getUserId(),
        booking.getCreatedBy(),
        booking.getStatus(),
        booking.getStatusReason(),
        booking.getItemId(),
        booking.getQuantity(),
        booking.getAmountMinor() == null
            ? null
            : new Money(booking.getAmountMinor(), booking.getCurrency()),
        booking.getExpiresAt(),
        booking.getCreatedAt(),
        booking.paymentStatus(),
        booking.paymentAttemptsRemaining(),
        new Links(self, payable ? self + "/payment" : null),
        null,
        null);
  }

  /** The same booking with the item's availability, or marked as missing it. */
  public BookingView withItem(Item found) {
    return found == null
        ? new BookingView(
            bookingId,
            userId,
            bookedBy,
            status,
            statusReason,
            itemId,
            quantity,
            amount,
            expiresAt,
            createdAt,
            paymentStatus,
            paymentAttemptsRemaining,
            links,
            null,
            List.of("item"))
        : new BookingView(
            bookingId,
            userId,
            bookedBy,
            status,
            statusReason,
            itemId,
            quantity,
            amount,
            expiresAt,
            createdAt,
            paymentStatus,
            paymentAttemptsRemaining,
            links,
            found,
            null);
  }
}
