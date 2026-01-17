package com.booking.orchestration.booking.service;

import java.time.Clock;

import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.booking.domain.BookingRepository;
import com.booking.orchestration.booking.domain.StatusReason;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Expires holds whose deadline passed with no payment in flight. Safe to run on every instance: the
 * version check lets only one of them expire a booking.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExpirySweep {

  private static final int BATCH = 100;

  private final BookingRepository bookings;
  private final BookingService service;
  private final Clock clock;

  @Scheduled(
      fixedDelayString = "${booking.expiry.interval:PT30S}",
      initialDelayString = "${booking.expiry.interval:PT30S}")
  public void run() {
    int expired;
    do {
      expired = 0;
      for (var id : bookings.findExpiredIds(clock.instant(), Limit.of(BATCH))) {
        try {
          service.expire(id, StatusReason.TIMEOUT);
          expired++;
        } catch (RuntimeException e) {
          // Changed since it was listed, or a passing fault; a later run sees it again if need be
          log.warn("Could not expire booking {}", id, e);
        }
      }
    } while (expired == BATCH); // a full batch means there may be more
  }
}
