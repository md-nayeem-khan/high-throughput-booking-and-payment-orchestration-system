package com.booking.orchestration.orchestration.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.common.jobs.JobMonitor;
import com.booking.orchestration.orchestration.config.SagaProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class SagaRecoveryTest {

  private final SagaCoordinator coordinator = mock(SagaCoordinator.class);
  private final SagaRunner runner = mock(SagaRunner.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final SagaProperties properties = new SagaProperties(null, 0, 0, null, 0, null, 50, null);
  private final SagaRecovery recovery =
      new SagaRecovery(
          coordinator,
          runner,
          properties,
          new JobMonitor(meters, Clock.systemUTC()),
          Duration.ofSeconds(30));

  private final UUID stuck = UUID.randomUUID();
  private final UUID due = UUID.randomUUID();

  @Test
  void onStartItResumesTheSagasThatStoppedMovingAndThenSweeps() {
    when(coordinator.stale(Duration.ofSeconds(30), 50)).thenReturn(List.of(stuck));
    when(coordinator.due(50)).thenReturn(List.of(due));

    recovery.onStart();

    verify(runner).run(stuck);
    verify(runner).run(due);
    assertThat(
            meters
                .get("job.items")
                .tag("job", "saga-recovery-startup")
                .tag("result", "handled")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void aSweepWithNothingDueDoesNothing() {
    when(coordinator.due(50)).thenReturn(List.of());

    assertThat(recovery.sweep()).isZero();

    verify(runner, never()).run(any());
  }

  @Test
  void aSweepThatFindsTheDatabaseDownIsAFailedRunNotAnException() {
    when(coordinator.due(50)).thenThrow(new IllegalStateException("database is down"));

    assertThat(recovery.sweep()).isZero();

    assertThat(
            meters
                .get("job.runs")
                .tag("job", "saga-recovery")
                .tag("outcome", "failure")
                .counter()
                .count())
        .isEqualTo(1);
  }
}
