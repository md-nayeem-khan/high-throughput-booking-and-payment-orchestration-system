package com.booking.orchestration.orchestration.saga;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaInstanceRepository;
import com.booking.orchestration.orchestration.domain.SagaStatus;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * What the sagas amount to: how many finished and how, how long they took, and how many are still
 * going or waiting for a person. The two gauges come from the database, so that every pod reports
 * the same number.
 */
@Slf4j
@Component
public class SagaMetrics {

  private static final Set<SagaStatus> DONE =
      Set.of(SagaStatus.COMPLETED, SagaStatus.COMPENSATED, SagaStatus.AUTH_FAILED);

  private final MeterRegistry meters;
  private final SagaInstanceRepository sagas;
  private final AtomicLong inProgress = new AtomicLong();
  private final AtomicLong manualReview = new AtomicLong();

  SagaMetrics(MeterRegistry meters, SagaInstanceRepository sagas) {
    this.meters = meters;
    this.sagas = sagas;
    meters.gauge("saga.in.progress", inProgress);
    meters.gauge("saga.manual.review", manualReview);
  }

  /** A saga reached an end state, or is now waiting for a person. */
  void reached(SagaInstance saga) {
    var status = saga.getStatus();
    if (!DONE.contains(status) && status != SagaStatus.MANUAL_REVIEW) {
      return;
    }
    meters.counter("saga.finished", "outcome", status.name().toLowerCase(Locale.ROOT)).increment();
    meters
        .timer("saga.duration", "outcome", status.name().toLowerCase(Locale.ROOT))
        .record(Duration.between(saga.getCreatedAt(), saga.getUpdatedAt()));
  }

  @Scheduled(fixedDelayString = "${saga.metrics-interval:PT15S}")
  void refresh() {
    try {
      manualReview.set(sagas.countByStatus(SagaStatus.MANUAL_REVIEW));
      inProgress.set(sagas.countByStatusNotIn(DONE) - manualReview.get());
    } catch (RuntimeException e) {
      log.debug("Could not count the sagas: {}", e.toString());
    }
  }
}
