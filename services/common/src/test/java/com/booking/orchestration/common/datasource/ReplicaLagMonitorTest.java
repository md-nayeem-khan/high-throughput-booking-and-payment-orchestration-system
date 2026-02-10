package com.booking.orchestration.common.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.common.datasource.ReplicaLagMonitor.ReplayStatus;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ReplicaLagMonitorTest {

  private static final Instant T0 = Instant.parse("2026-02-10T12:00:00Z");

  private final MutableClock clock = new MutableClock(T0);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeDatabase database = new FakeDatabase();
  private final ReadReplicaProperties properties =
      new ReadReplicaProperties(
          List.of("a", "b"), Duration.ofSeconds(1), Duration.ofSeconds(1), 0, null, null);
  private final ReplicaLagMonitor monitor =
      new ReplicaLagMonitor(database, List.of("replica-1", "replica-2"), properties, clock, meters);

  /** The primary's position and what each replica answers, set by the test. */
  static final class FakeDatabase implements ReplicaLagMonitor.Database {

    final AtomicReference<Long> primary = new AtomicReference<>(100L);
    final Map<String, ReplayStatus> replicas = new HashMap<>();

    @Override
    public long primaryLsn() {
      var lsn = primary.get();
      if (lsn == null) {
        throw new IllegalStateException("primary down");
      }
      return lsn;
    }

    @Override
    public ReplayStatus replica(String name) {
      var status = replicas.get(name);
      if (status == null) {
        throw new IllegalStateException(name + " down");
      }
      return status;
    }
  }

  private void replayed(String replica, long lsn) {
    database.replicas.put(replica, new ReplayStatus(true, lsn));
  }

  private double gauge(String name, String replica) {
    return meters.get(name).tag("replica", replica).gauge().value();
  }

  @Test
  void aReplicaThatHasReplayedTheLatestPositionIsNotBehind() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);

    monitor.check();

    assertThat(monitor.lag("replica-1")).isZero();
    assertThat(monitor.usable(null)).containsExactly("replica-1", "replica-2");
    assertThat(gauge("platform.db.replica.lag", "replica-1")).isZero();
    assertThat(gauge("platform.db.replica.up", "replica-2")).isEqualTo(1);
  }

  @Test
  void anIdlePrimaryDoesNotMakeTheReplicasLookBehind() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    for (var i = 0; i < 30; i++) {
      monitor.check();
      clock.advance(Duration.ofSeconds(1));
    }
    monitor.check();

    assertThat(monitor.lag("replica-1")).isZero();
  }

  @Test
  void theLagIsTheTimeSinceThePrimaryWasWhereTheReplicaIs() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    monitor.check();
    for (var lsn = 200L; lsn <= 500; lsn += 100) {
      clock.advance(Duration.ofMillis(500));
      database.primary.set(lsn);
      // replica-1 keeps up; replica-2 stays where it was
      replayed("replica-1", lsn);
      monitor.check();
    }

    assertThat(monitor.lag("replica-1")).isZero();
    assertThat(monitor.lag("replica-2")).isEqualTo(Duration.ofSeconds(2));
    assertThat(monitor.usable(null)).containsExactly("replica-1");
    assertThat(gauge("platform.db.replica.lag", "replica-2")).isEqualTo(2.0);
  }

  @Test
  void aReplicaServesACallerOnlyOnceItHasTheirWrite() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    monitor.check();
    clock.advance(Duration.ofMillis(300));
    var wrote = clock.instant();
    clock.advance(Duration.ofMillis(100));
    database.primary.set(200L);
    replayed("replica-1", 200);
    monitor.check();

    // replica-2 is 400 ms behind: fine for others, but it lacks the write
    assertThat(monitor.usable(null)).containsExactly("replica-1", "replica-2");
    assertThat(monitor.usable(wrote)).containsExactly("replica-1");
    assertThat(monitor.usable(Instant.MAX)).isEmpty();
  }

  @Test
  void aPromotedReplicaLacksNothing() {
    database.replicas.put("replica-1", new ReplayStatus(false, 0));
    replayed("replica-2", 50);

    monitor.check();

    assertThat(monitor.lag("replica-1")).isZero();
    assertThat(monitor.usable(clock.instant())).containsExactly("replica-1");
    // replica-2 has not even replayed the first position seen: how far behind is unknown
    assertThat(monitor.usable(null)).containsExactly("replica-1");
  }

  @Test
  void anUnreachableReplicaGetsNoReads() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    monitor.check();
    database.replicas.remove("replica-2");

    monitor.check();

    assertThat(monitor.usable(null)).containsExactly("replica-1");
    assertThat(monitor.lag("replica-2")).isNull();
    assertThat(gauge("platform.db.replica.up", "replica-2")).isZero();
    assertThat(gauge("platform.db.replica.lag", "replica-2")).isNaN();

    replayed("replica-2", 100);
    monitor.check();
    assertThat(monitor.usable(null)).containsExactly("replica-1", "replica-2");
  }

  @Test
  void beforeThePrimaryHasBeenReadNothingIsKnown() {
    database.primary.set(null);
    replayed("replica-1", 100);
    replayed("replica-2", 100);

    monitor.check();

    assertThat(monitor.lag("replica-1")).isNull();
    assertThat(monitor.usable(null)).isEmpty();
  }

  @Test
  void whenThePrimaryCannotBeReadTheLagGrowsFromItsLastKnownPosition() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    monitor.check();
    database.primary.set(null);
    clock.advance(Duration.ofMillis(1500));

    monitor.check();

    assertThat(monitor.lag("replica-1")).isEqualTo(Duration.ofMillis(1500));
    assertThat(monitor.usable(null)).isEmpty();
  }

  @Test
  void aReplicaBehindEveryKnownPositionIsAtLeastThatFarBehind() {
    replayed("replica-1", 100);
    replayed("replica-2", 10);
    monitor.check();
    clock.advance(Duration.ofSeconds(3));
    database.primary.set(200L);

    monitor.check();

    assertThat(monitor.lag("replica-2")).isEqualTo(Duration.ofSeconds(3));
  }

  @Test
  void anOldCheckProvesNothing() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    monitor.check();

    clock.advance(Duration.ofSeconds(4));

    assertThat(monitor.usable(null)).isEmpty();
  }

  @Test
  void runsOnItsOwnThreadUntilClosed() {
    replayed("replica-1", 100);
    replayed("replica-2", 100);
    var running =
        new ReplicaLagMonitor(
            database,
            List.of("replica-1"),
            new ReadReplicaProperties(List.of("a"), null, Duration.ofMillis(20), 0, null, null),
            java.time.Clock.systemUTC(),
            new SimpleMeterRegistry());
    running.afterPropertiesSet();
    try {
      org.awaitility.Awaitility.await()
          .atMost(Duration.ofSeconds(5))
          .until(() -> running.lag("replica-1") != null);
    } finally {
      running.destroy();
    }
  }

  @Test
  void readsWalPositions() {
    assertThat(ReplicaLagMonitor.parseLsn("0/0")).isZero();
    assertThat(ReplicaLagMonitor.parseLsn("16/B374D848")).isEqualTo(0x16_B374D848L);
    assertThat(ReplicaLagMonitor.parseLsn("FFFFFFFF/FFFFFFFF")).isEqualTo(-1L);
    assertThatThrownBy(() -> ReplicaLagMonitor.parseLsn("nonsense"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void defaults() {
    var defaults = new ReadReplicaProperties(List.of(" ", "r1:5433 "), null, null, 0, null, null);

    assertThat(defaults.hosts()).containsExactly("r1:5433");
    assertThat(defaults.maxLag()).isEqualTo(Duration.ofSeconds(1));
    assertThat(defaults.checkInterval()).isEqualTo(Duration.ofSeconds(1));
    assertThat(defaults.poolSize()).isEqualTo(5);
    assertThat(defaults.readYourWrites()).isEqualTo(Duration.ofMinutes(1));
    assertThat(defaults.clockSkew()).isEqualTo(Duration.ofMillis(250));
    assertThat(new ReadReplicaProperties(null, null, null, 0, null, null).hosts()).isEmpty();
  }
}
