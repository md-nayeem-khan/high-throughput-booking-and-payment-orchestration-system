package com.booking.orchestration.common.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ReplicaRoutingDataSourceTest {

  private static final Instant NOW = Instant.parse("2026-02-10T12:00:00Z");

  private final HikariDataSource primary = new HikariDataSource();
  private final HikariDataSource replica1 = new HikariDataSource();
  private final HikariDataSource replica2 = new HikariDataSource();
  private final ReplicaLagMonitor monitor = mock(ReplicaLagMonitor.class);
  private final RecentWrites writes = RecentWrites.inMemory(Duration.ofMinutes(1));
  private final AtomicReference<String> caller = new AtomicReference<>();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final ReplicaRoutingDataSource routing;

  ReplicaRoutingDataSourceTest() {
    var replicas = new LinkedHashMap<String, HikariDataSource>();
    replicas.put("replica-1", replica1);
    replicas.put("replica-2", replica2);
    routing =
        new ReplicaRoutingDataSource(
            primary,
            replicas,
            monitor,
            writes,
            () -> Optional.ofNullable(caller.get()),
            Duration.ofMillis(250),
            new MutableClock(NOW),
            meters);
  }

  @AfterEach
  void endTransaction() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  private static void inTransaction(boolean readOnly) {
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(readOnly);
  }

  private Object onReplica() {
    return in(ReplicaReads.Mode.OWN_WRITES, routing);
  }

  private static Object in(ReplicaReads.Mode mode, ReplicaRoutingDataSource routing) {
    var before = ReplicaReads.enter(mode);
    try {
      return routing.determineCurrentLookupKey();
    } finally {
      ReplicaReads.exit(before);
    }
  }

  private double reads(String target, String reason) {
    var counter = meters.find("platform.db.reads").tag("target", target).tag("reason", reason);
    return counter.counter() == null ? 0 : counter.counter().count();
  }

  @Test
  void writesAndUnmarkedReadsGoToThePrimary() {
    when(monitor.usable(any())).thenReturn(List.of("replica-1"));
    assertThat(routing.determineCurrentLookupKey()).isEqualTo("primary");

    inTransaction(false);
    assertThat(onReplica()).isEqualTo("primary");
    endTransaction();

    // Every Spring Data find is a read-only transaction: not enough to leave the primary
    inTransaction(true);
    assertThat(routing.determineCurrentLookupKey()).isEqualTo("primary");
  }

  @Test
  void markedReadsTakeTurnsOnTheUsableReplicas() {
    when(monitor.usable(isNull())).thenReturn(List.of("replica-1", "replica-2"));
    inTransaction(true);

    assertThat(List.of(onReplica(), onReplica(), onReplica()))
        .containsExactly("replica-1", "replica-2", "replica-1");
    assertThat(reads("replica", "ok")).isEqualTo(3);
  }

  @Test
  void withNoUsableReplicaThePrimaryServes() {
    when(monitor.usable(any())).thenReturn(List.of());
    inTransaction(true);

    assertThat(onReplica()).isEqualTo("primary");
    assertThat(reads("primary", "no-replica")).isEqualTo(1);
  }

  @Test
  void aCallerWhoWroteReadsWhatTheyWrote() {
    caller.set("alice");
    inTransaction(false);
    routing.determineCurrentLookupKey();
    TransactionSynchronizationUtils.triggerAfterCommit();
    endTransaction();
    assertThat(writes.lastWrite("alice")).contains(NOW);

    var mustHave = NOW.plusMillis(250);
    when(monitor.usable(isNull())).thenReturn(List.of("replica-1", "replica-2"));
    when(monitor.usable(mustHave)).thenReturn(List.of());
    inTransaction(true);
    assertThat(onReplica()).isEqualTo("primary");
    assertThat(reads("primary", "read-your-writes")).isEqualTo(1);

    when(monitor.usable(mustHave)).thenReturn(List.of("replica-2"));
    assertThat(onReplica()).isEqualTo("replica-2");

    // A read that does not need her own writes is not held back by them
    when(monitor.usable(mustHave)).thenReturn(List.of());
    assertThat(in(ReplicaReads.Mode.ANY, routing)).isIn("replica-1", "replica-2");

    // Nor are someone else's reads
    caller.set("bob");
    assertThat(onReplica()).isIn("replica-1", "replica-2");
  }

  @Test
  void aWriteThatIsNotCommittedIsNotRemembered() {
    caller.set("alice");
    inTransaction(false);
    routing.determineCurrentLookupKey();
    TransactionSynchronizationUtils.triggerAfterCompletion(1);

    assertThat(writes.lastWrite("alice")).isEmpty();
  }

  @Test
  void writesWithoutACallerOrTransactionAreNotRemembered() {
    routing.determineCurrentLookupKey();
    inTransaction(false);
    routing.determineCurrentLookupKey();

    assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
  }

  @Test
  void anUnknownLastWriteSendsTheCallerToThePrimary() {
    caller.set("alice");
    var unknown =
        new ReplicaRoutingDataSource(
            primary,
            java.util.Map.of("replica-1", replica1),
            monitor,
            new RecentWrites() {
              @Override
              public void wrote(String who, Instant at) {}

              @Override
              public Optional<Instant> lastWrite(String who) {
                return Optional.of(Instant.MAX);
              }
            },
            () -> Optional.of("alice"),
            Duration.ofMillis(250),
            new MutableClock(NOW),
            meters);
    when(monitor.usable(Instant.MAX)).thenReturn(List.of());
    when(monitor.usable(isNull())).thenReturn(List.of("replica-1"));
    inTransaction(true);

    assertThat(in(ReplicaReads.Mode.OWN_WRITES, unknown)).isEqualTo("primary");
  }

  @Test
  void listsEveryPoolPrimaryFirst() {
    assertThat(routing.pools()).hasSize(3).first().isSameAs(primary);
    assertThat(routing.primary()).isSameAs(primary);
  }

  @Test
  void anInnerMarkLastsUntilItEnds() {
    var outer = ReplicaReads.enter(ReplicaReads.Mode.OWN_WRITES);
    var inner = ReplicaReads.enter(ReplicaReads.Mode.ANY);
    assertThat(ReplicaReads.current()).isEqualTo(ReplicaReads.Mode.ANY);
    ReplicaReads.exit(inner);
    assertThat(ReplicaReads.current()).isEqualTo(ReplicaReads.Mode.OWN_WRITES);
    ReplicaReads.exit(outer);
    assertThat(ReplicaReads.current()).isEqualTo(ReplicaReads.Mode.NONE);
  }
}
