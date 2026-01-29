package com.booking.orchestration.orchestration.saga;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.jobs.JobMonitor;
import com.booking.orchestration.orchestration.config.SagaProperties;

import lombok.extern.slf4j.Slf4j;

/**
 * The saga recovery job. It finds the sagas nobody is working on and drives them: those left behind
 * by a pod that stopped (their lease ran out), and those waiting for a retry that is now due. A
 * saga resumes where it is: a finished step is not repeated, an unfinished one is repeated under
 * the same key, and one that cannot go on is compensated (before the pivot) or handed to a person
 * (after it). Sagas that wait for a person are not touched.
 *
 * <p>At start it also looks for the sagas that have not moved for 30 seconds, which are the ones a
 * crash left. The job is idempotent: a saga another pod works on, or that is not due, is left alone
 * by {@link SagaCoordinator#drive}. Both runs are watched by the {@code job.*} metrics.
 */
@Slf4j
@Component
public class SagaRecovery {

  static final String SWEEP_JOB = "saga-recovery";
  static final String STARTUP_JOB = "saga-recovery-startup";

  private final SagaCoordinator coordinator;
  private final SagaRunner runner;
  private final SagaProperties properties;
  private final JobMonitor jobs;
  private final Duration staleAfter;

  public SagaRecovery(
      SagaCoordinator coordinator,
      SagaRunner runner,
      SagaProperties properties,
      JobMonitor jobs,
      @Value("${saga.recovery-stale-after:PT30S}") Duration staleAfter) {
    this.coordinator = coordinator;
    this.runner = runner;
    this.properties = properties;
    this.jobs = jobs;
    this.staleAfter = staleAfter;
  }

  /** On start, so that a restarted service does not wait for the first interval. */
  @EventListener(ApplicationReadyEvent.class)
  void onStart() {
    jobs.runCounting(
        STARTUP_JOB,
        () -> {
          var stale = coordinator.stale(staleAfter, properties.recoveryBatch());
          if (!stale.isEmpty()) {
            log.info("Resuming {} saga(s) that stopped moving", stale.size());
          }
          stale.forEach(runner::run);
          return stale.size();
        });
    sweep();
  }

  @Scheduled(
      fixedDelayString = "${saga.recovery-interval-ms:15000}",
      initialDelayString = "${saga.recovery-interval-ms:15000}")
  public int sweep() {
    return jobs.runCounting(
        SWEEP_JOB,
        () -> {
          var due = coordinator.due(properties.recoveryBatch());
          if (!due.isEmpty()) {
            log.info("Recovering {} saga(s)", due.size());
          }
          due.forEach(runner::run);
          return due.size();
        });
  }
}
