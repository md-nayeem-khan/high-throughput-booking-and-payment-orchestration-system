package com.booking.orchestration.booking.service;

import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.common.events.EventOutbox;
import com.booking.orchestration.common.events.EventTopics;
import com.booking.orchestration.events.BookingCancelled;
import com.booking.orchestration.events.BookingConfirmed;
import com.booking.orchestration.events.BookingCreated;

import lombok.RequiredArgsConstructor;

/**
 * The booking's events. They go to the outbox, so call these inside the transaction that changes
 * the booking: the event is sent if and only if that change committed.
 */
@Component
@RequiredArgsConstructor
class BookingEvents {

  private static final String AGGREGATE = "booking";

  private final EventOutbox outbox;
  private final Clock clock;

  void created(Booking booking) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.BOOKING,
        AGGREGATE,
        booking.getId().toString(),
        BookingCreated.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setBookingId(booking.getId().toString())
            .setUserId(booking.getUserId())
            .setItemId(booking.getItemId())
            .setQuantity(booking.getQuantity())
            .setStatus(booking.getStatus().name())
            .setAmountMinor(booking.getAmountMinor())
            .setCurrency(booking.getCurrency())
            .setExpiresAt(booking.getExpiresAt())
            .build());
  }

  /** Publishes what a booking became; moves that nobody else cares about publish nothing. */
  void changed(Booking booking) {
    var id = UUID.randomUUID();
    var key = booking.getId().toString();
    var reason = booking.getStatusReason() == null ? null : booking.getStatusReason().name();
    if (booking.getStatus() == BookingStatus.CONFIRMED) {
      outbox.append(
          id,
          EventTopics.BOOKING,
          AGGREGATE,
          key,
          BookingConfirmed.newBuilder()
              .setEventId(id.toString())
              .setOccurredAt(clock.instant())
              .setBookingId(key)
              .setUserId(booking.getUserId())
              .setItemId(booking.getItemId())
              .setQuantity(booking.getQuantity())
              .setAmountMinor(booking.getAmountMinor())
              .setCurrency(booking.getCurrency())
              .build());
    } else if (booking.getStatus() == BookingStatus.CANCELLED
        || booking.getStatus() == BookingStatus.EXPIRED) {
      outbox.append(
          id,
          EventTopics.BOOKING,
          AGGREGATE,
          key,
          BookingCancelled.newBuilder()
              .setEventId(id.toString())
              .setOccurredAt(clock.instant())
              .setBookingId(key)
              .setUserId(booking.getUserId())
              .setItemId(booking.getItemId())
              .setQuantity(booking.getQuantity())
              .setStatus(booking.getStatus().name())
              .setReason(reason)
              .build());
    }
  }
}
