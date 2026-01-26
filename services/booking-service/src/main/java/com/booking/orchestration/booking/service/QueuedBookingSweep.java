package com.booking.orchestration.booking.service;

import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.booking.domain.BookingRepository;
import com.booking.orchestration.booking.domain.BookingStatus;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Holds the inventory of bookings accepted while inventory was down. Safe on every instance: a hold
 * is idempotent per booking and the version check lets one of them price the booking.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QueuedBookingSweep {

  private static final int BATCH = 50;

  private final BookingRepository bookings;
  private final BookingService service;
  private final BookingMetrics metrics;

  @Scheduled(
      fixedDelayString = "${booking.queue.interval:PT15S}",
      initialDelayString = "${booking.queue.interval:PT15S}")
  public void run() {
    try {
      settle();
    } finally {
      metrics.queueDepth(bookings.countByStatus(BookingStatus.QUEUED));
    }
  }

  private void settle() {
    for (var id : bookings.findQueuedIds(Limit.of(BATCH))) {
      try {
        if (!service.promote(id)) {
          // Still unreachable or gone: the rest would fail the same way, so wait for the next run
          return;
        }
      } catch (RuntimeException e) {
        log.warn("Could not take queued booking {} off the queue", id, e);
        return;
      }
    }
  }
}
