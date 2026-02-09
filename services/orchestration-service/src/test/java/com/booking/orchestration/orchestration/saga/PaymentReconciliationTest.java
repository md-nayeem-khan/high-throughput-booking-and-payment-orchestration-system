package com.booking.orchestration.orchestration.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import com.booking.orchestration.orchestration.client.PaymentClient.Position;
import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaInstanceRepository;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class PaymentReconciliationTest {

  private final PaymentClient payments = mock(PaymentClient.class);
  private final BookingClient bookings = mock(BookingClient.class);
  private final InventoryClient inventory = mock(InventoryClient.class);
  private final SagaInstanceRepository sagas = mock(SagaInstanceRepository.class);
  private final JobCursors cursors = mock(JobCursors.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private final PaymentReconciliation job = job(100, 50);

  private PaymentReconciliation job(int batch, int maxPages) {
    return new PaymentReconciliation(
        payments,
        bookings,
        inventory,
        sagas,
        new JobMonitor(meters, Clock.systemUTC()),
        meters,
        cursors,
        Duration.ofMinutes(2),
        batch,
        maxPages);
  }

  private static final Instant T0 = Instant.parse("2026-02-01T10:00:00Z");

  private final UUID bookingId = UUID.randomUUID();
  private final UUID paymentId = UUID.randomUUID();
  private final CapturedPayment captured =
      new CapturedPayment(paymentId, bookingId, 25_800, "USD", T0);

  private void captured(CapturedPayment... found) {
    when(payments.capturedAfter(Duration.ofMinutes(2), null, 100)).thenReturn(List.of(found));
  }

  /** A payment captured `second` seconds after T0, whose booking has `status`. */
  private CapturedPayment payment(int second, String status) {
    var payment =
        new CapturedPayment(
            UUID.randomUUID(), UUID.randomUUID(), 100, "USD", T0.plusSeconds(second));
    when(bookings.find(payment.bookingId()))
        .thenReturn(
            Optional.of(new BookingClient.Booking(payment.bookingId(), status, "item-" + second)));
    return payment;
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
    var other = new CapturedPayment(UUID.randomUUID(), UUID.randomUUID(), 100, "USD", T0);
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
    when(payments.capturedAfter(any(), any(), org.mockito.ArgumentMatchers.anyInt()))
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

  @Test
  void goesOnFromTheCursorAndMovesItPastWhatIsInOrder() {
    var from = new Position(T0, UUID.randomUUID());
    when(cursors.load(PaymentReconciliation.JOB)).thenReturn(Optional.of(from));
    var first = payment(1, "CONFIRMED");
    var second = payment(2, "COMPLETED");
    when(payments.capturedAfter(Duration.ofMinutes(2), from, 100))
        .thenReturn(List.of(first, second));

    job.reconcile();

    verify(cursors).advance(PaymentReconciliation.JOB, second.position());
  }

  @Test
  void theCursorStopsBeforeAPaymentWhoseSagaIsStillRunning() {
    var first = payment(1, "CONFIRMED");
    var running = payment(2, "PENDING_PAYMENT");
    var third = payment(3, "EXPIRED");
    when(sagas.findFirstByBookingIdAndStatusNotIn(eq(running.bookingId()), any()))
        .thenReturn(Optional.of(mock(SagaInstance.class)));
    when(payments.capturedAfter(Duration.ofMinutes(2), null, 100))
        .thenReturn(List.of(first, running, third));

    var result = job.reconcile();

    // The orphan after it is still settled; only the cursor waits
    assertThat(result.handled()).isEqualTo(1);
    verify(payments).refund("reconcile-refund-" + third.paymentId(), third.paymentId());
    verify(cursors).advance(PaymentReconciliation.JOB, first.position());
  }

  @Test
  void aFailedPaymentIsAskedAboutAgainOnTheNextRun() {
    var failing = payment(1, "CONFIRMED");
    when(bookings.find(failing.bookingId()))
        .thenThrow(new ParticipantUnavailableException("down", null));
    when(payments.capturedAfter(Duration.ofMinutes(2), null, 100)).thenReturn(List.of(failing));

    assertThat(job.reconcile().failed()).isEqualTo(1);

    verify(cursors, never()).advance(any(), any());
  }

  @Test
  void readsPageAfterPageUntilAShortOne() {
    var paging = job(2, 50);
    var a = payment(1, "CONFIRMED");
    var b = payment(2, "CONFIRMED");
    var c = payment(3, "CONFIRMED");
    when(payments.capturedAfter(Duration.ofMinutes(2), null, 2)).thenReturn(List.of(a, b));
    when(payments.capturedAfter(Duration.ofMinutes(2), b.position(), 2)).thenReturn(List.of(c));

    paging.reconcile();

    verify(cursors).advance(PaymentReconciliation.JOB, c.position());
  }

  @Test
  void aRunReadsAtMostMaxPages() {
    var limited = job(1, 2);
    var a = payment(1, "CONFIRMED");
    var b = payment(2, "CONFIRMED");
    when(payments.capturedAfter(Duration.ofMinutes(2), null, 1)).thenReturn(List.of(a));
    when(payments.capturedAfter(Duration.ofMinutes(2), a.position(), 1)).thenReturn(List.of(b));

    limited.reconcile();

    verify(payments, times(2)).capturedAfter(any(), any(), org.mockito.ArgumentMatchers.anyInt());
    verify(cursors).advance(PaymentReconciliation.JOB, b.position());
  }

  @Test
  void nothingNewLeavesTheCursorWhereItIs() {
    var from = new Position(T0, UUID.randomUUID());
    when(cursors.load(PaymentReconciliation.JOB)).thenReturn(Optional.of(from));
    when(payments.capturedAfter(Duration.ofMinutes(2), from, 100)).thenReturn(List.of());

    job.reconcile();

    verify(cursors, never()).advance(any(), any());
  }

  @Test
  void positionsAreOrderedByTimeThenId() {
    var low = new UUID(0, 1);
    var high = new UUID(0, 2);

    assertThat(new Position(T0, high)).isLessThan(new Position(T0.plusSeconds(1), low));
    assertThat(new Position(T0, low)).isLessThan(new Position(T0, high));
    assertThat(new Position(T0, low).compareTo(new Position(T0, low))).isZero();
  }
}
