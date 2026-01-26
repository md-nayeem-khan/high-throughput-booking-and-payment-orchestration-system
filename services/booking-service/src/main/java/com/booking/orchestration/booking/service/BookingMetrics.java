package com.booking.orchestration.booking.service;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.booking.orchestration.booking.domain.BookingStatus;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The business numbers of the booking flow: what became of each request, and how bookings move
 * between statuses. The success rate, the funnel and the queue on the dashboards come from these.
 */
@Component
public class BookingMetrics {

  private final MeterRegistry meters;
  private final AtomicLong queued = new AtomicLong();

  BookingMetrics(MeterRegistry meters) {
    this.meters = meters;
    meters.gauge("booking.queue.depth", queued);
  }

  /** A request to create a booking ended as `outcome`: created, queued, or the reason it failed. */
  void request(String outcome) {
    meters.counter("booking.requests", "outcome", outcome).increment();
  }

  /** The reason of a refusal, as a label. */
  static String outcomeOf(Enum<?> code) {
    return code.name().toLowerCase(Locale.ROOT);
  }

  /** A booking entered `to`. Counted once the change is committed, so that a rollback is not. */
  void statusChange(BookingStatus to) {
    Runnable count = () -> meters.counter("booking.status.changes", "to", to.name()).increment();
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      count.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(new AfterCommit(count));
  }

  /** Runs `action` once the transaction has committed, and never if it rolled back. */
  private static final class AfterCommit implements TransactionSynchronization {

    private final Runnable action;

    AfterCommit(Runnable action) {
      this.action = action;
    }

    @Override
    public void afterCommit() {
      action.run();
    }
  }

  /** A queued booking left the queue, or stayed: promoted, sold_out, timeout or unavailable. */
  void queueSettled(String result) {
    meters.counter("booking.queue.promoted", "result", result).increment();
  }

  void queueDepth(long depth) {
    queued.set(depth);
  }
}
