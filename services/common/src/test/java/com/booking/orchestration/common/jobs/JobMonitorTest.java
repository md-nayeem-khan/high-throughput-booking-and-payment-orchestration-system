package com.booking.orchestration.common.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class JobMonitorTest {

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final Instant now = Instant.parse("2026-01-29T12:00:00Z");
  private final JobMonitor monitor = new JobMonitor(meters, Clock.fixed(now, ZoneOffset.UTC));

  private double count(String name, String... tags) {
    return meters.get(name).tags(tags).counter().count();
  }

  @Test
  void aSuccessfulRunIsCountedTimedAndStampedWithTheTime() {
    var handled = monitor.runCounting("expiry", () -> 3);

    assertThat(handled).isEqualTo(3);
    assertThat(count("job.runs", "job", "expiry", "outcome", "success")).isEqualTo(1);
    assertThat(count("job.items", "job", "expiry", "result", "handled")).isEqualTo(3);
    assertThat(meters.get("job.duration").tag("job", "expiry").timer().count()).isEqualTo(1);
    assertThat(
            meters.get("job.last.success.timestamp.seconds").tag("job", "expiry").gauge().value())
        .isEqualTo(now.getEpochSecond());
  }

  @Test
  void aRunWithFailedItemsIsPartialAndDoesNotCountAsAFreshSuccess() {
    var result = monitor.run("reconcile", () -> new JobMonitor.Result(2, 1));

    assertThat(result.failed()).isEqualTo(1);
    assertThat(count("job.runs", "job", "reconcile", "outcome", "partial")).isEqualTo(1);
    assertThat(count("job.items", "job", "reconcile", "result", "failed")).isEqualTo(1);
    assertThat(meters.find("job.last.success.timestamp.seconds").gauge()).isNull();
  }

  @Test
  void aRunThatThrowsIsAFailureAndTheSchedulerNeverSeesIt() {
    var result =
        monitor.run(
            "recovery",
            () -> {
              throw new IllegalStateException("database is down");
            });

    assertThat(result).isEqualTo(JobMonitor.Result.NOTHING);
    assertThat(count("job.runs", "job", "recovery", "outcome", "failure")).isEqualTo(1);
    assertThat(meters.get("job.duration").tag("job", "recovery").timer().count()).isEqualTo(1);
  }

  @Test
  void aRunThatFindsNothingIsStillASuccessAndTheStampMovesOn() {
    monitor.run("idle", () -> JobMonitor.Result.NOTHING);
    monitor.run("idle", () -> JobMonitor.Result.NOTHING);

    assertThat(count("job.runs", "job", "idle", "outcome", "success")).isEqualTo(2);
    assertThat(count("job.items", "job", "idle", "result", "handled")).isZero();
  }
}
