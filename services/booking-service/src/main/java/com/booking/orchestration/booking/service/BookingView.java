package com.booking.orchestration.booking.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.booking.domain.PaymentStatus;
import com.booking.orchestration.booking.domain.StatusReason;
import com.fasterxml.jackson.annotation.JsonInclude;

/** A booking as the API shows it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingView(
    UUID bookingId,
    String userId,
    String bookedBy,
    BookingStatus status,
    StatusReason statusReason,
    String itemId,
    int quantity,
    Money amount,
    Instant expiresAt,
    Instant createdAt,
    PaymentStatus paymentStatus,
    int paymentAttemptsRemaining,
    Links links,
    Item item,
    List<String> missing) {

  public BookingView {
    missing = missing == null ? null : List.copyOf(missing);
  }

  /** Live availability of the booked item; shown on request, and only if inventory answers. */
  public record Item(int available, boolean stale) {}

  public record Money(long amountMinor, String currency) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Links(String self, String payment) {}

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
