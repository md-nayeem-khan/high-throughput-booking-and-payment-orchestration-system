package com.booking.orchestration.booking.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

class BookingTest {

  private static final Instant NOW = Instant.parse("2026-01-01T12:00:00.123456789Z");
  private static final Instant DEADLINE = NOW.plusSeconds(600);

  private final Booking booking =
      Booking.hold(UUID.randomUUID(), "u1", "item-1", 2, 500, "USD", DEADLINE, NOW);

  @Test
  void startsAsAnUnpaidHoldWithTimesTheDatabaseCanKeep() {
    assertThat(booking.getStatus()).isEqualTo(BookingStatus.PENDING_PAYMENT);
    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.NONE);
    assertThat(booking.paymentAttemptsRemaining()).isEqualTo(3);
    assertThat(booking.getCreatedAt()).isEqualTo(Instant.parse("2026-01-01T12:00:00.123456Z"));
  }

  @Test
  void isConfirmedThenCompletedAndRepeatsChangeNothing() {
    assertThat(booking.confirm(NOW)).isTrue();
    assertThat(booking.confirm(NOW)).isFalse();
    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.CONFIRMED);

    assertThat(booking.complete(NOW)).isTrue();
    assertThat(booking.complete(NOW)).isFalse();
    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.CONFIRMED);
  }

  @Test
  void acceptsALateConfirmation() {
    assertThat(booking.confirm(DEADLINE.plusSeconds(60))).isTrue();
  }

  @Test
  void isCancelledOnce() {
    assertThat(booking.cancel(NOW)).isTrue();
    assertThat(booking.cancel(NOW)).isFalse();
    assertThat(booking.getStatusReason()).isEqualTo(StatusReason.USER_CANCELLED);
  }

  @Test
  void knowsWhetherItsHoldRanOut() {
    assertThat(booking.holdHasRunOut(NOW)).isFalse();
    assertThat(booking.holdHasRunOut(DEADLINE)).isTrue();
  }

  @Test
  void anUnpaidBookingMayBeExpiredBeforeItsDeadlineAsStale() {
    assertThat(booking.expire(StatusReason.STALE_PENDING, NOW)).isTrue();

    assertThat(booking.getStatusReason()).isEqualTo(StatusReason.STALE_PENDING);
  }

  @Test
  void expiresOnTimeoutOnlyOnceTheDeadlinePassed() {
    assertRefused(() -> booking.expire(StatusReason.TIMEOUT, NOW), ErrorCode.INVALID_STATE);

    assertThat(booking.expire(StatusReason.TIMEOUT, DEADLINE)).isTrue();
    assertThat(booking.expire(StatusReason.TIMEOUT, DEADLINE)).isFalse();
  }

  @Test
  void expiresEarlyWhenPaymentAttemptsRunOut() {
    assertThat(booking.expire(StatusReason.PAYMENT_ATTEMPTS_EXHAUSTED, NOW)).isTrue();
  }

  @Test
  void refusesTransitionsTheStateMachineDoesNotHave() {
    assertRefused(() -> booking.complete(NOW), ErrorCode.INVALID_STATE);
    booking.confirm(NOW);

    assertRefused(() -> booking.cancel(NOW), ErrorCode.INVALID_STATE);
    assertRefused(() -> booking.expire(StatusReason.TIMEOUT, DEADLINE), ErrorCode.INVALID_STATE);
  }

  @Test
  void cannotBeCancelledOrExpiredWhilePaymentIsInFlight() {
    ReflectionTestUtils.setField(booking, "paymentInFlight", true);

    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.PROCESSING);
    assertRefused(() -> booking.cancel(NOW), ErrorCode.PAYMENT_IN_PROGRESS);
    assertRefused(
        () -> booking.expire(StatusReason.TIMEOUT, DEADLINE), ErrorCode.PAYMENT_IN_PROGRESS);

    booking.confirm(NOW);
    assertThat(booking.isPaymentInFlight()).isFalse();
  }

  @Test
  void isRefundedOnceAfterItWasPaidFor() {
    assertRefused(() -> booking.refund(NOW), ErrorCode.INVALID_STATE);
    booking.confirm(NOW);
    booking.complete(NOW);

    assertThat(booking.refund(NOW)).isTrue();
    assertThat(booking.refund(NOW)).isFalse();
    assertThat(booking.getStatus()).isEqualTo(BookingStatus.CANCELLED);
    assertThat(booking.getStatusReason()).isEqualTo(StatusReason.REFUNDED);
    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
  }

  @Test
  void remembersThePartnerThatMadeIt() {
    assertThat(booking.getCreatedBy()).isNull();
    assertThat(booking.bookedBy("partner-1").getCreatedBy()).isEqualTo("partner-1");
  }

  @Test
  void showsAFailedAttemptAsDeclined() {
    ReflectionTestUtils.setField(booking, "paymentAttempts", (short) 1);

    assertThat(booking.paymentStatus()).isEqualTo(PaymentStatus.DECLINED);
    assertThat(booking.paymentAttemptsRemaining()).isEqualTo(2);
  }

  private static void assertRefused(Runnable change, ErrorCode code) {
    var refusal = catchThrowableOfType(change::run, BookingException.class);
    assertThat(refusal.getCode()).isEqualTo(code);
  }
}
