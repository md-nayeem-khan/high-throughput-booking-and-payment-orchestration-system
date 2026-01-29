package com.booking.orchestration.orchestration.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.common.jobs.JobMonitor;
import com.booking.orchestration.orchestration.client.BookingClient;
import com.booking.orchestration.orchestration.client.InventoryClient;
import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.ParticipantUnavailableException;
import com.booking.orchestration.orchestration.client.PaymentClient;
import com.booking.orchestration.orchestration.client.PaymentClient.CapturedPayment;
import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaInstanceRepository;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class PaymentReconciliationTest {

  private final PaymentClient payments = mock(PaymentClient.class);
  private final BookingClient bookings = mock(BookingClient.class);
  private final InventoryClient inventory = mock(InventoryClient.class);
  private final SagaInstanceRepository sagas = mock(SagaInstanceRepository.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private final PaymentReconciliation job =
      new PaymentReconciliation(
          payments,
          bookings,
          inventory,
          sagas,
          new JobMonitor(meters, Clock.systemUTC()),
          meters,
          Duration.ofMinutes(2),
          100);

  private final UUID bookingId = UUID.randomUUID();
  private final UUID paymentId = UUID.randomUUID();
  private final CapturedPayment captured = new CapturedPayment(paymentId, bookingId, 25_800, "USD");

  private void captured(CapturedPayment... found) {
    when(payments.capturedBefore(Duration.ofMinutes(2), 100)).thenReturn(List.of(found));
  }

  private void bookingIs(String status) {
    when(bookings.find(bookingId))
        .thenReturn(Optional.of(new BookingClient.Booking(bookingId, status, "item-1")));
  }

  private double counted(String outcome) {
    return meters.get("payment.reconciliation").tag("outcome", outcome).counter().count();
  }

  @Test
  void aPaymentOfAConfirmedBookingIsLeftAlone() {
    captured(captured);
    bookingIs("CONFIRMED");

    var result = job.reconcile();

    assertThat(result.handled()).isZero();
    verify(payments, never()).refund(anyString(), any());
    verify(bookings, never()).confirm(any());
  }

  @Test
  void aPaymentWhoseSagaIsStillRunningIsLeftToIt() {
    captured(captured);
    when(sagas.findFirstByBookingIdAndStatusNotIn(eq(bookingId), any()))
        .thenReturn(Optional.of(mock(SagaInstance.class)));

    assertThat(job.reconcile().handled()).isZero();

    verify(bookings, never()).find(any());
  }

  @Test
  void aPaidBookingThatIsStillPendingIsSoldAndConfirmed() {
    captured(captured);
    bookingIs("PENDING_PAYMENT");

    var result = job.reconcile();

    assertThat(result.handled()).isEqualTo(1);
    verify(inventory).confirm("item-1", bookingId);
    verify(bookings).confirm(bookingId);
    verify(payments, never()).refund(anyString(), any());
    assertThat(counted("confirmed")).isEqualTo(1);
  }

  @Test
  void aPaymentOfAnEndedBookingIsRefundedUnderAKeyOfItsOwn() {
    captured(captured);
    bookingIs("EXPIRED");

    var result = job.reconcile();

    assertThat(result.handled()).isEqualTo(1);
    verify(payments).refund("reconcile-refund-" + paymentId, paymentId);
    verify(bookings, never()).confirm(any());
    assertThat(counted("refunded")).isEqualTo(1);
  }

  @Test
  void aPaymentOfAnUnknownBookingIsRefunded() {
    captured(captured);
    when(bookings.find(bookingId)).thenReturn(Optional.empty());

    job.reconcile();

    verify(payments).refund("reconcile-refund-" + paymentId, paymentId);
  }

  @Test
  void aPendingBookingWhoseHoldIsGoneCannotBeSoldSoThePaymentIsRefunded() {
    captured(captured);
    bookingIs("PENDING_PAYMENT");
    doThrow(new ParticipantRejectedException(409, "the hold is gone", null))
        .when(inventory)
        .confirm("item-1", bookingId);

    job.reconcile();

    verify(bookings, never()).confirm(any());
    verify(payments).refund("reconcile-refund-" + paymentId, paymentId);
  }

  @Test
  void aFailureOnOnePaymentDoesNotStopTheOthers() {
    var other = new CapturedPayment(UUID.randomUUID(), UUID.randomUUID(), 100, "USD");
    captured(captured, other);
    when(bookings.find(bookingId)).thenThrow(new ParticipantUnavailableException("down", null));
    when(bookings.find(other.bookingId()))
        .thenReturn(Optional.of(new BookingClient.Booking(other.bookingId(), "CANCELLED", "i")));

    var result = job.reconcile();

    assertThat(result.failed()).isEqualTo(1);
    assertThat(result.handled()).isEqualTo(1);
    verify(payments).refund("reconcile-refund-" + other.paymentId(), other.paymentId());
  }

  @Test
  void theScheduledRunIsWatchedAndNeverThrows() {
    when(payments.capturedBefore(any(), org.mockito.ArgumentMatchers.anyInt()))
        .thenThrow(new ParticipantUnavailableException("down", null));

    job.run();

    assertThat(
            meters
                .get("job.runs")
                .tag("job", "payment-reconciliation")
                .tag("outcome", "failure")
                .counter()
                .count())
        .isEqualTo(1);
  }
}
