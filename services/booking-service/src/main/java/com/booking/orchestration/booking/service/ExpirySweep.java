package com.booking.orchestration.booking.service;

import java.time.Clock;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.booking.domain.BookingRepository;
import com.booking.orchestration.common.jobs.JobMonitor;

import lombok.extern.slf4j.Slf4j;

/**
 * The booking expiration job: every minute it expires the unpaid bookings that are overdue, or
 * older than five minutes, and with no payment in flight. Expiring ends the booking and releases
 * its inventory, so it is the compensation of a hold nobody paid for. The job is idempotent and
 * safe to run on every instance: the version check lets only one of them expire a booking, and a
 * booking that is no longer pending is not listed.
 */
@Slf4j
@Component
public class ExpirySweep {

  static final String JOB = "booking-expiration";
  private static final int BATCH = 100;

  private final BookingRepository bookings;
  private final BookingService service;
  private final Clock clock;
  private final JobMonitor jobs;
  private final Duration pendingMaxAge;

  public ExpirySweep(
      BookingRepository bookings,
      BookingService service,
      Clock clock,
      JobMonitor jobs,
      @Value("${booking.expiry.pending-max-age:PT5M}") Duration pendingMaxAge) {
    this.bookings = bookings;
    this.service = service;
    this.clock = clock;
    this.jobs = jobs;
    this.pendingMaxAge = pendingMaxAge;
  }

  @Scheduled(
      fixedDelayString = "${booking.expiry.interval:PT1M}",
      initialDelayString = "${booking.expiry.interval:PT1M}")
  public void run() {
    jobs.run(JOB, this::expire);
  }

  private JobMonitor.Result expire() {
    var handled = 0;
    var failed = 0;
    int batch;
    do {
      batch = 0;
      var now = clock.instant();
      for (var id : bookings.findExpiredIds(now, now.minus(pendingMaxAge), Limit.of(BATCH))) {
        try {
          service.expireUnpaid(id);
          handled++;
          batch++;
        } catch (RuntimeException e) {
          // Changed since it was listed, or a passing fault; a later run sees it again if need be
          failed++;
          log.warn("Could not expire booking {}", id, e);
        }
      }
    } while (batch == BATCH); // a full batch means there may be more
    return new JobMonitor.Result(handled, failed);
  }
}
