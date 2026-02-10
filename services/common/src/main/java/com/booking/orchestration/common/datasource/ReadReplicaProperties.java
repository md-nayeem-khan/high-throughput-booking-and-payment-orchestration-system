package com.booking.orchestration.common.datasource;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The read replicas of a service's database (docs/read-replicas.md). Without hosts, every query
 * goes to {@code spring.datasource.url} as before.
 *
 * @param hosts the replicas, as {@code host} or {@code host:port}; each gets a pool of its own, on
 *     the database, user and parameters of {@code spring.datasource.url}
 * @param maxLag a replica further behind the primary than this gets no reads
 * @param checkInterval how often the lag of every replica is measured
 * @param poolSize the connections of each replica's pool
 * @param readYourWrites how long a caller's last write is remembered: while a replica may not have
 *     it yet, that caller's reads go to a replica that has, or to the primary
 * @param clockSkew how far the clocks of two pods may differ, added to the time of a write, since
 *     one pod may write and another read
 */
@ConfigurationProperties("platform.datasource.read-replicas")
public record ReadReplicaProperties(
    List<String> hosts,
    Duration maxLag,
    Duration checkInterval,
    int poolSize,
    Duration readYourWrites,
    Duration clockSkew) {

  public ReadReplicaProperties {
    hosts =
        hosts == null
            ? List.of()
            : hosts.stream().map(String::trim).filter(h -> !h.isEmpty()).toList();
    maxLag = maxLag == null ? Duration.ofSeconds(1) : maxLag;
    checkInterval = checkInterval == null ? Duration.ofSeconds(1) : checkInterval;
    poolSize = poolSize <= 0 ? 5 : poolSize;
    readYourWrites = readYourWrites == null ? Duration.ofMinutes(1) : readYourWrites;
    clockSkew = clockSkew == null ? Duration.ofMillis(250) : clockSkew;
  }
}
