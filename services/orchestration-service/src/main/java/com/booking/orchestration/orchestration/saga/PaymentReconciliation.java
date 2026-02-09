package com.booking.orchestration.orchestration.saga;

import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.jobs.JobMonitor;
import com.booking.orchestration.orchestration.client.BookingClient;
import com.booking.orchestration.orchestration.client.InventoryClient;
import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.PaymentClient;
import com.booking.orchestration.orchestration.client.PaymentClient.CapturedPayment;
import com.booking.orchestration.orchestration.domain.SagaInstanceRepository;
import com.booking.orchestration.orchestration.domain.SagaStatus;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * The orphaned payment reconciliation job. Money that was taken must belong to a confirmed booking.
 * Every five minutes it looks at the payments captured more than two minutes ago and, for each one
 * whose booking is not confirmed, finishes what the saga could not: it confirms the booking if its
 * hold is still good, and refunds the payment if the booking is gone, ended or cannot be sold.
 *
 * <p>It walks forward through the captured payments, oldest first, page after page, and keeps where
 * it got to in job_cursors: a payment it has looked at is not read again. The cursor stops before
 * the first payment it could not settle (its saga is still running, or a participant failed), so
 * the next run looks at that one again. (Reading the oldest page on every run, as it did, never got
 * past the first page of payments that had nothing wrong with them.)
 *
 * <p>Idempotent: confirming a confirmed booking and refunding a refunded payment (under a key of
 * its own) change nothing, so the job may run on every pod, and a run cut short is simply repeated.
 * A payment whose saga is still running is left to that saga.
 */
@Slf4j
@Component
public class PaymentReconciliation {

  static final String JOB = "payment-reconciliation";
  private final PaymentClient payments;
  private final BookingClient bookings;
  private final InventoryClient inventory;
  private final SagaInstanceRepository sagas;
  private final JobMonitor jobs;
  private final MeterRegistry meters;
  private final JobCursors cursors;
  private final Duration grace;
  private final int batch;
  private final int maxPages;

  public PaymentReconciliation(
      PaymentClient payments,
      BookingClient bookings,
      InventoryClient inventory,
      SagaInstanceRepository sagas,
      JobMonitor jobs,
      MeterRegistry meters,
      JobCursors cursors,
      @Value("${saga.reconciliation.grace:PT2M}") Duration grace,
      @Value("${saga.reconciliation.batch:100}") int batch,
      @Value("${saga.reconciliation.max-pages:50}") int maxPages) {
    this.payments = payments;
    this.bookings = bookings;
    this.inventory = inventory;
    this.sagas = sagas;
    this.jobs = jobs;
    this.meters = meters;
    this.cursors = cursors;
    this.grace = grace;
    this.batch = batch;
    this.maxPages = maxPages;
  }

  @Scheduled(
      fixedDelayString = "${saga.reconciliation.interval:PT5M}",
      initialDelayString = "${saga.reconciliation.interval:PT5M}")
  public void run() {
    jobs.run(JOB, this::reconcile);
  }

  /** What became of one payment. */
  enum Settlement {
    /** Its booking is confirmed: nothing to do. */
    IN_ORDER,
    /** It was an orphan: its booking was confirmed or the money refunded. */
    SETTLED,
    /** Its saga is still working on it: ask again on the next run. */
    SAGA_RUNNING
  }

  JobMonitor.Result reconcile() {
    var handled = 0;
    var failed = 0;
    var start = cursors.load(JOB).orElse(null);
    var done = start; // everything up to here is settled
    var blocked = false; // a payment could not be settled: the cursor stays before it
    var after = start;
    for (var pages = 0; pages < maxPages; pages++) {
      var page = payments.capturedAfter(grace, after, batch);
      for (var payment : page) {
        Settlement settlement;
        try {
          settlement = settle(payment);
        } catch (RuntimeException e) {
          // The participant is unavailable or refused: the next run asks again
          failed++;
          log.warn("Could not reconcile payment {}: {}", payment.paymentId(), e.toString());
          settlement = Settlement.SAGA_RUNNING;
        }
        if (settlement == Settlement.SETTLED) {
          handled++;
        }
        blocked |= settlement == Settlement.SAGA_RUNNING;
        if (!blocked) {
          done = payment.position();
        }
      }
      if (page.size() < batch) {
        break;
      }
      after = page.get(page.size() - 1).position();
    }
    if (done != null && (start == null || done.compareTo(start) > 0)) {
      cursors.advance(JOB, done);
    }
    return new JobMonitor.Result(handled, failed);
  }

  private Settlement settle(CapturedPayment payment) {
    if (sagas
        .findFirstByBookingIdAndStatusNotIn(payment.bookingId(), SagaStatus.finishedOrWaiting())
        .isPresent()) {
      return Settlement.SAGA_RUNNING;
    }
    var booking = bookings.find(payment.bookingId()).orElse(null);
    if (booking != null
        && (booking.status().equals("CONFIRMED") || booking.status().equals("COMPLETED"))) {
      return Settlement.IN_ORDER;
    }
    if (booking != null
        && booking.status().equals("PENDING_PAYMENT")
        && sell(payment, booking.itemId())) {
      bookings.confirm(payment.bookingId());
      count("confirmed");
      log.warn(
          "Payment {} had no confirmed booking: booking {} confirmed",
          payment.paymentId(),
          payment.bookingId());
      return Settlement.SETTLED;
    }
    refund(payment.paymentId());
    count("refunded");
    log.warn(
        "Payment {} had no confirmed booking and none could be made: refunded",
        payment.paymentId());
    return Settlement.SETTLED;
  }

  /** Sells the units of the hold; false if the hold is gone, so the booking cannot be honoured. */
  private boolean sell(CapturedPayment payment, String itemId) {
    try {
      inventory.confirm(itemId, payment.bookingId());
      return true;
    } catch (ParticipantRejectedException e) {
      return false;
    }
  }

  private void refund(UUID paymentId) {
    payments.refund("reconcile-refund-" + paymentId, paymentId);
  }

  private void count(String outcome) {
    meters.counter("payment.reconciliation", "outcome", outcome).increment();
  }
}
