package com.booking.orchestration.orchestration.saga;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.orchestration.config.SagaProperties;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Finds the sagas nobody is working on and drives them: those left behind by a pod that stopped
 * (their lease ran out), and those waiting for a retry that is now due. A saga resumes where it is:
 * a finished step is not repeated, an unfinished one is repeated under the same key. Sagas that
 * wait for a person are not touched.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SagaRecovery {

  private final SagaCoordinator coordinator;
  private final SagaRunner runner;
  private final SagaProperties properties;

  /** On start, so that a restarted service does not wait for the first interval. */
  @EventListener(ApplicationReadyEvent.class)
  void onStart() {
    sweep();
  }

  @Scheduled(
      fixedDelayString = "${saga.recovery-interval-ms:15000}",
      initialDelayString = "${saga.recovery-interval-ms:15000}")
  public int sweep() {
    var due = coordinator.due(properties.recoveryBatch());
    if (!due.isEmpty()) {
      log.info("Recovering {} saga(s)", due.size());
    }
    due.forEach(runner::run);
    return due.size();
  }
}
