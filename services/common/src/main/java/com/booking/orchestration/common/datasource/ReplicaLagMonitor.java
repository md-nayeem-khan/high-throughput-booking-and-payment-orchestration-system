package com.booking.orchestration.common.datasource;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * How far each replica is behind the primary, in time.
 *
 * <p>Every {@code check-interval} it notes the primary's WAL position ({@code pg_current_wal_lsn})
 * with the time, then asks each replica how far it has replayed ({@code pg_last_wal_replay_lsn}). A
 * replica that has replayed the position noted at time T has every transaction committed before T:
 * it is <em>caught up to</em> T, and its lag is the time since. This holds on an idle primary too,
 * where the time of the last replayed transaction ({@code pg_last_xact_replay_timestamp}) would
 * report a growing lag that is not there.
 *
 * <p>The same instant answers read-your-writes exactly: a caller who committed at W may read from a
 * replica caught up to W or later.
 */
@Slf4j
public class ReplicaLagMonitor implements InitializingBean, DisposableBean {

  /** Where the replica is: replaying WAL, and how far; or not in recovery (promoted). */
  public record ReplayStatus(boolean inRecovery, long replayedLsn) {}

  /** The questions the monitor asks; JDBC in a service, a fake in a test. */
  public interface Database {

    long primaryLsn();

    ReplayStatus replica(String name);
  }

  private record Sample(Instant at, long lsn) {}

  /** What the last check found of one replica. */
  static final class Replica {

    final String name;
    volatile boolean up;
    volatile Instant caughtUpTo = Instant.MIN;
    volatile Instant checkedAt = Instant.MIN;
    volatile Duration lag;

    Replica(String name) {
      this.name = name;
    }
  }

  private final Database database;
  private final ReadReplicaProperties properties;
  private final Clock clock;
  private final Map<String, Replica> replicas = new LinkedHashMap<>();
  private final Deque<Sample> samples = new ArrayDeque<>();
  private final Duration keep;
  private ScheduledExecutorService scheduler;

  public ReplicaLagMonitor(
      Database database,
      List<String> names,
      ReadReplicaProperties properties,
      Clock clock,
      MeterRegistry meters) {
    this.database = database;
    this.properties = properties;
    this.clock = clock;
    // Enough to tell how far behind a replica is that has fallen well past the limit
    this.keep = max(Duration.ofMinutes(5), properties.maxLag().multipliedBy(10));
    for (var name : names) {
      var replica = new Replica(name);
      replicas.put(name, replica);
      Gauge.builder("platform.db.replica.lag", replica, r -> r.up ? seconds(r.lag) : Double.NaN)
          .description("How far the replica is behind the primary, at the last check")
          .baseUnit("seconds")
          .tag("replica", name)
          .register(meters);
      Gauge.builder("platform.db.replica.up", replica, r -> r.up ? 1 : 0)
          .description("1 if the last check reached the replica")
          .tag("replica", name)
          .register(meters);
    }
  }

  @Override
  public void afterPropertiesSet() {
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            task -> {
              var thread = new Thread(task, "replica-lag-monitor");
              thread.setDaemon(true);
              return thread;
            });
    var every = properties.checkInterval().toMillis();
    scheduler.scheduleWithFixedDelay(this::checkQuietly, 0, every, TimeUnit.MILLISECONDS);
  }

  @Override
  public void destroy() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  private void checkQuietly() {
    try {
      check();
    } catch (RuntimeException e) {
      log.warn("Checking the replicas' lag failed: {}", e.toString());
    }
  }

  /** One round: the primary's position, then every replica's. */
  void check() {
    try {
      var at = clock.instant();
      var lsn = database.primaryLsn();
      synchronized (samples) {
        samples.addLast(new Sample(at, lsn));
        while (!samples.isEmpty() && samples.peekFirst().at().isBefore(at.minus(keep))) {
          samples.removeFirst();
        }
      }
    } catch (RuntimeException e) {
      // The replicas can still be measured against the positions noted before
      log.warn("Could not read the primary's WAL position: {}", e.toString());
    }
    for (var replica : replicas.values()) {
      check(replica);
    }
  }

  private void check(Replica replica) {
    var wasUp = replica.up;
    try {
      var status = database.replica(replica.name);
      var now = clock.instant();
      if (!status.inRecovery()) {
        // Promoted (a failover made it the primary): nothing is missing from it
        replica.caughtUpTo = now;
      } else {
        var reached = caughtUpTo(status.replayedLsn());
        if (reached != null && reached.isAfter(replica.caughtUpTo)) {
          replica.caughtUpTo = reached;
        }
      }
      var since = behindAllFrom(replica.caughtUpTo);
      // Unknown until the primary's position has been read once
      replica.lag = since == null ? null : Duration.between(since, now);
      replica.checkedAt = now;
      replica.up = true;
      if (!wasUp) {
        log.info("Replica {} is reachable, {} behind", replica.name, replica.lag);
      }
    } catch (RuntimeException e) {
      replica.up = false;
      if (wasUp) {
        log.warn("Replica {} is unreachable; reads go elsewhere: {}", replica.name, e.toString());
      }
    }
  }

  /** The latest time at which the primary was at or before {@code replayed}; null if none kept. */
  private Instant caughtUpTo(long replayed) {
    synchronized (samples) {
      var newestFirst = samples.descendingIterator();
      while (newestFirst.hasNext()) {
        var sample = newestFirst.next();
        if (Long.compareUnsigned(sample.lsn(), replayed) <= 0) {
          return sample.at();
        }
      }
      return null;
    }
  }

  /**
   * Since when the replica lacks transactions: for one behind every position kept, at least since
   * the oldest; null when no position of the primary is known yet.
   */
  private Instant behindAllFrom(Instant caughtUpTo) {
    if (!caughtUpTo.equals(Instant.MIN)) {
      return caughtUpTo;
    }
    synchronized (samples) {
      return samples.isEmpty() ? null : samples.peekFirst().at();
    }
  }

  /**
   * The replicas that may serve a read now: reached at a recent check, at most {@code max-lag}
   * behind, and caught up to {@code mustHave} (the caller's last write), if given.
   */
  List<String> usable(Instant mustHave) {
    var now = clock.instant();
    // A check that has not run for a while (the monitor is stuck) proves nothing
    var fresh = now.minus(properties.checkInterval().multipliedBy(3));
    java.util.ArrayList<String> usable = null;
    for (var replica : replicas.values()) {
      if (replica.up
          && replica.checkedAt.isAfter(fresh)
          && replica.lag != null
          // Behind every position kept: the lag is only a lower bound
          && !replica.caughtUpTo.equals(Instant.MIN)
          && replica.lag.compareTo(properties.maxLag()) <= 0
          && (mustHave == null || !replica.caughtUpTo.isBefore(mustHave))) {
        if (usable == null) {
          usable = new java.util.ArrayList<>(replicas.size());
        }
        usable.add(replica.name);
      }
    }
    return usable == null ? Collections.emptyList() : usable;
  }

  /** The replica's lag at the last check, or null if it was unreachable. */
  Duration lag(String name) {
    var replica = replicas.get(name);
    return replica == null || !replica.up ? null : replica.lag;
  }

  /** A WAL position as PostgreSQL prints it ({@code 16/B374D848}), as a number. */
  static long parseLsn(String text) {
    var slash = text.indexOf('/');
    if (slash < 0) {
      throw new IllegalArgumentException("Not a WAL position: " + text);
    }
    return Long.parseLong(text.substring(0, slash), 16) << 32
        | Long.parseLong(text.substring(slash + 1), 16);
  }

  private static double seconds(Duration duration) {
    return duration == null ? Double.NaN : duration.toNanos() / 1e9;
  }

  private static Duration max(Duration a, Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  /** Asks over JDBC: the primary's pool for its position, each replica's pool for its replay. */
  static Database jdbc(DataSource primary, Map<String, DataSource> replicas) {
    return new Database() {
      @Override
      public long primaryLsn() {
        try (var connection = primary.getConnection();
            var statement = connection.createStatement()) {
          statement.setQueryTimeout(5);
          try (var row = statement.executeQuery("SELECT pg_current_wal_lsn()::text")) {
            row.next();
            return parseLsn(row.getString(1));
          }
        } catch (SQLException e) {
          throw new IllegalStateException(e.getMessage(), e);
        }
      }

      @Override
      public ReplayStatus replica(String name) {
        try (var connection = replicas.get(name).getConnection();
            var statement = connection.createStatement()) {
          statement.setQueryTimeout(5);
          try (var row =
              statement.executeQuery(
                  "SELECT pg_is_in_recovery(), pg_last_wal_replay_lsn()::text")) {
            row.next();
            var inRecovery = row.getBoolean(1);
            var replayed = row.getString(2);
            return new ReplayStatus(inRecovery, replayed == null ? 0 : parseLsn(replayed));
          }
        } catch (SQLException e) {
          throw new IllegalStateException(e.getMessage(), e);
        }
      }
    };
  }
}
