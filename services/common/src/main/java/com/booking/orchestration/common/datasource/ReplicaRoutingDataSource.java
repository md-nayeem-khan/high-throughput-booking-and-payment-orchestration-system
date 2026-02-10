package com.booking.orchestration.common.datasource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Sends each transaction to the primary or to a replica, when it takes its connection.
 *
 * <ul>
 *   <li>Reads marked {@link ReplicaRead}: a replica that the {@link ReplicaLagMonitor} found at
 *       most {@code max-lag} behind and, if the caller wrote recently, caught up to that write; the
 *       replicas take turns. With none such, the primary.
 *   <li>Everything else: the primary. A read-write transaction of an authenticated caller notes the
 *       time of its commit, for that caller's next reads.
 * </ul>
 *
 * Wrapped in a LazyConnectionDataSourceProxy, so that the decision is made at the first query, once
 * the transaction's read-only flag is known.
 */
public final class ReplicaRoutingDataSource extends AbstractRoutingDataSource {

  static final String PRIMARY = "primary";

  private final HikariDataSource primary;
  private final Map<String, HikariDataSource> replicas;
  private final ReplicaLagMonitor monitor;
  private final RecentWrites recentWrites;
  private final CallerIdentity callers;
  private final Duration clockSkew;
  private final Clock clock;
  private final MeterRegistry meters;
  private final AtomicInteger turn = new AtomicInteger();

  public ReplicaRoutingDataSource(
      HikariDataSource primary,
      Map<String, HikariDataSource> replicas,
      ReplicaLagMonitor monitor,
      RecentWrites recentWrites,
      CallerIdentity callers,
      Duration clockSkew,
      Clock clock,
      MeterRegistry meters) {
    this.primary = primary;
    this.replicas = Map.copyOf(replicas);
    this.monitor = monitor;
    this.recentWrites = recentWrites;
    this.callers = callers;
    this.clockSkew = clockSkew;
    this.clock = clock;
    this.meters = meters;
    var targets = new HashMap<Object, Object>(replicas);
    targets.put(PRIMARY, primary);
    setTargetDataSources(targets);
    setDefaultTargetDataSource(primary);
    // An unknown key is a bug, not a reason to read the primary silently
    setLenientFallback(false);
    afterPropertiesSet();
  }

  @Override
  protected Object determineCurrentLookupKey() {
    if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      noteWrite();
      return PRIMARY;
    }
    var mode = ReplicaReads.current();
    if (mode == ReplicaReads.Mode.NONE) {
      return PRIMARY;
    }
    var mustHave =
        mode == ReplicaReads.Mode.OWN_WRITES
            ? callers.current().flatMap(recentWrites::lastWrite).map(this::plusSkew).orElse(null)
            : null;
    var usable = monitor.usable(mustHave);
    if (usable.isEmpty()) {
      var reason =
          mustHave != null && !monitor.usable(null).isEmpty() ? "read-your-writes" : "no-replica";
      count(PRIMARY, reason);
      return PRIMARY;
    }
    var replica = usable.get(Math.floorMod(turn.getAndIncrement(), usable.size()));
    count("replica", "ok");
    return replica;
  }

  private Instant plusSkew(Instant wrote) {
    return wrote.equals(Instant.MAX) ? wrote : wrote.plus(clockSkew);
  }

  /** In a read-write transaction of a caller: after the commit, remember when it happened. */
  private void noteWrite() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    callers
        .current()
        .ifPresent(
            caller ->
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        recentWrites.wrote(caller, clock.instant());
                      }
                    }));
  }

  private void count(String target, String reason) {
    meters.counter("platform.db.reads", "target", target, "reason", reason).increment();
  }

  /** Every pool: the primary's first. For changing the credentials of all of them. */
  public List<HikariDataSource> pools() {
    var pools = new ArrayList<HikariDataSource>(replicas.size() + 1);
    pools.add(primary);
    pools.addAll(replicas.values());
    return pools;
  }

  /** The primary's pool, for what must never go to a replica (migrations). */
  public DataSource primary() {
    return primary;
  }
}
