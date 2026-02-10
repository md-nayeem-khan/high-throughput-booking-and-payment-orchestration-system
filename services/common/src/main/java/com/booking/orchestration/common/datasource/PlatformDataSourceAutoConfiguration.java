package com.booking.orchestration.common.datasource;

import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Read replicas (docs/read-replicas.md), when {@code platform.datasource.read-replicas.hosts} names
 * any. Replaces Spring Boot's data source with the primary's pool and one pool per replica behind a
 * {@link ReplicaRoutingDataSource}. Migrations run on the primary's pool.
 */
@AutoConfiguration(before = DataSourceAutoConfiguration.class)
@ConditionalOnClass({HikariDataSource.class, LazyConnectionDataSourceProxy.class})
@ConditionalOnExpression("!'${platform.datasource.read-replicas.hosts:}'.trim().isEmpty()")
@EnableConfigurationProperties({DataSourceProperties.class, ReadReplicaProperties.class})
public class PlatformDataSourceAutoConfiguration {

  private static final Pattern JDBC_URL =
      Pattern.compile("^(jdbc:postgresql://)([^/?]+)(.*)$", Pattern.CASE_INSENSITIVE);

  /** Spring Boot's pool, as it would build it, under its usual settings (spring.datasource.*). */
  @Bean
  @FlywayDataSource
  @ConfigurationProperties("spring.datasource.hikari")
  HikariDataSource primaryDataSource(DataSourceProperties properties) {
    return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
  }

  @Bean
  ReplicaLagMonitor replicaLagMonitor(
      HikariDataSource primaryDataSource,
      ReadReplicaPools replicaPools,
      ReadReplicaProperties properties,
      ObjectProvider<Clock> clock,
      MeterRegistry meters) {
    var pools = new LinkedHashMap<String, DataSource>(replicaPools.pools());
    return new ReplicaLagMonitor(
        ReplicaLagMonitor.jdbc(primaryDataSource, pools),
        pools.keySet().stream().toList(),
        properties,
        clock.getIfAvailable(Clock::systemUTC),
        meters);
  }

  @Bean(destroyMethod = "close")
  ReadReplicaPools replicaPools(
      HikariDataSource primaryDataSource,
      ReadReplicaProperties properties,
      DataSourceProperties dataSource,
      Environment environment,
      MeterRegistry meters) {
    var service = environment.getProperty("spring.application.name", "service");
    var pools = new LinkedHashMap<String, HikariDataSource>();
    var number = 0;
    for (var host : properties.hosts()) {
      number++;
      var name = "replica-" + number;
      var config = new HikariConfig();
      primaryDataSource.copyStateTo(config);
      config.setJdbcUrl(replicaUrl(dataSource.determineUrl(), host));
      config.setPoolName(service + "-" + name);
      config.setMaximumPoolSize(properties.poolSize());
      config.setMinimumIdle(Math.min(2, properties.poolSize()));
      config.setReadOnly(true);
      // A replica that is down must not stop the service: its reads go to the primary
      config.setInitializationFailTimeout(-1);
      // Its own pool metrics (hikaricp_*{pool="<service>-replica-N"}); the two settings exclude
      // each other, and the primary's may carry either
      if (config.getMetricRegistry() != null) {
        config.setMetricRegistry(null);
      }
      config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(meters));
      pools.put(name, new HikariDataSource(config));
    }
    return new ReadReplicaPools(pools);
  }

  @Bean
  RecentWrites recentWrites(
      ReadReplicaProperties properties,
      ObjectProvider<StringRedisTemplate> redis,
      Environment environment,
      MeterRegistry meters) {
    var useRedis = environment.getProperty("platform.redis.enabled", Boolean.class, true);
    var template = useRedis ? redis.getIfAvailable() : null;
    if (template == null) {
      return RecentWrites.inMemory(properties.readYourWrites());
    }
    var service = environment.getProperty("spring.application.name", "service");
    return RecentWrites.redis(template, service, properties.readYourWrites(), meters);
  }

  @Bean
  ReplicaRoutingDataSource replicaRoutingDataSource(
      HikariDataSource primaryDataSource,
      ReadReplicaPools replicaPools,
      ReplicaLagMonitor replicaLagMonitor,
      RecentWrites recentWrites,
      ReadReplicaProperties properties,
      ObjectProvider<Clock> clock,
      MeterRegistry meters) {
    return new ReplicaRoutingDataSource(
        primaryDataSource,
        replicaPools.pools(),
        replicaLagMonitor,
        recentWrites,
        CallerIdentity.fromSecurityContext(),
        properties.clockSkew(),
        clock.getIfAvailable(Clock::systemUTC),
        meters);
  }

  /** What JPA, JdbcTemplate and the transaction manager use. */
  @Bean
  @Primary
  DataSource dataSource(ReplicaRoutingDataSource replicaRoutingDataSource) {
    return new LazyConnectionDataSourceProxy(replicaRoutingDataSource);
  }

  @Bean
  ReplicaReadAspect replicaReadAspect() {
    return new ReplicaReadAspect();
  }

  /**
   * The primary's JDBC URL with another host: same database, same parameters.
   *
   * @param host {@code host} (port 5432) or {@code host:port}
   */
  static String replicaUrl(String primaryUrl, String host) {
    var matcher = JDBC_URL.matcher(primaryUrl);
    if (!matcher.matches()) {
      throw new IllegalArgumentException(
          "Read replicas need a jdbc:postgresql:// URL to derive theirs from, not " + primaryUrl);
    }
    var authority = host.contains(":") ? host : host + ":5432";
    return matcher.group(1) + authority + matcher.group(3);
  }

  /** The replicas' pools, by name (replica-1, replica-2, ...), closed with the context. */
  public record ReadReplicaPools(Map<String, HikariDataSource> pools) implements AutoCloseable {

    public ReadReplicaPools {
      pools = Collections.unmodifiableMap(new LinkedHashMap<>(pools));
    }

    @Override
    public void close() {
      pools.values().forEach(HikariDataSource::close);
    }
  }
}
