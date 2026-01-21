package com.booking.orchestration.orchestration.saga;

import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/** Runs sagas in the background. A saga that is not run now is run by the recovery sweep. */
@Slf4j
@Component
public class SagaRunner {

  private final TaskExecutor executor;
  private final SagaCoordinator coordinator;

  SagaRunner(@Qualifier("sagaExecutor") TaskExecutor executor, SagaCoordinator coordinator) {
    this.executor = executor;
    this.coordinator = coordinator;
  }

  public void run(UUID sagaId) {
    try {
      executor.execute(() -> drive(sagaId));
    } catch (RejectedExecutionException e) {
      log.warn("Saga {} left to the recovery sweep: the executor is full", sagaId);
    }
  }

  private void drive(UUID sagaId) {
    try {
      coordinator.drive(sagaId);
    } catch (RuntimeException e) {
      log.error("Saga {} failed unexpectedly; the recovery sweep will retry", sagaId, e);
    }
  }
}
