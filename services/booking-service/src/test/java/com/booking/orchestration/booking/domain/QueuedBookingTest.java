package com.booking.orchestration.booking.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.booking.error.BookingException;

class QueuedBookingTest {

  private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

  private final Booking booking = Booking.queued(UUID.randomUUID(), "u1", "item-1", 2, NOW);

  @Test
  void startsQueuedWithNoPriceAndNoDeadline() {
    assertThat(booking.getStatus()).isEqualTo(BookingStatus.QUEUED);
    assertThat(booking.getAmountMinor()).isNull();
    assertThat(booking.getExpiresAt()).isNull();
    assertThat(booking.paymentAttemptsRemaining()).isZero();
  }

  @Test
  void isPricedOnceAndRepeatingChangesNothing() {
    assertThat(booking.price(500, "USD", NOW.plusSeconds(600), NOW)).isTrue();
    assertThat(booking.price(500, "USD", NOW.plusSeconds(600), NOW)).isFalse();
    assertThat(booking.getStatus()).isEqualTo(BookingStatus.PENDING_PAYMENT);
    assertThat(booking.getAmountMinor()).isEqualTo(500);
    assertThat(booking.paymentAttemptsRemaining()).isEqualTo(3);
  }

  @Test
  void canBeCancelledOrAbandonedButNotBoth() {
    assertThat(booking.abandon(StatusReason.QUEUE_TIMEOUT, NOW)).isTrue();
    assertThat(booking.abandon(StatusReason.QUEUE_TIMEOUT, NOW)).isFalse();
    assertThat(booking.getStatusReason()).isEqualTo(StatusReason.QUEUE_TIMEOUT);
    assertThatThrownBy(() -> booking.cancel(NOW)).isInstanceOf(BookingException.class);
  }

  @Test
  void cancelsWhileQueued() {
    assertThat(booking.cancel(NOW)).isTrue();
    assertThat(booking.getStatus()).isEqualTo(BookingStatus.CANCELLED);
  }

  @Test
  void aPricedBookingCannotBeAbandonedOrPricedAfterConfirming() {
    booking.price(500, "USD", NOW.plusSeconds(600), NOW);
    assertThatThrownBy(() -> booking.abandon(StatusReason.SOLD_OUT, NOW))
        .isInstanceOf(BookingException.class);
    booking.confirm(NOW);
    assertThatThrownBy(() -> booking.price(1, "USD", NOW, NOW))
        .isInstanceOf(BookingException.class);
  }
}
