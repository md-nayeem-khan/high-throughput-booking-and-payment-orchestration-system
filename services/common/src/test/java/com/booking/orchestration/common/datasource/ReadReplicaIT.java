package com.booking.orchestration.common.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Reads and writes against a real primary and a streaming replica of it. */
class ReadReplicaIT {

  static final Network NETWORK = Network.newNetwork();

  /** The primary, which also accepts replication connections. */
  static final PostgreSQLContainer<?> PRIMARY =
      new PostgreSQLContainer<>("postgres:15-alpine")
          .withNetwork(NETWORK)
          .withNetworkAliases("primary")
          .withCopyToContainer(
              Transferable.of(
                  "echo 'host replication all all scram-sha-256' >> \"$PGDATA/pg_hba.conf\"\n"),
              "/docker-entrypoint-initdb.d/10-replication.sh");

  /** A hot standby: a base backup of the primary, then its WAL as it streams. */
  static final GenericContainer<?> REPLICA =
      new GenericContainer<>("postgres:15-alpine")
          .withNetwork(NETWORK)
          .withEnv("PGPASSWORD", "test")
          .withCreateContainerCmdModifier(command -> command.withUser("postgres"))
          .withCommand(
              "sh",
              "-c",
              "pg_basebackup -h primary -U test -D /tmp/standby -R -X stream"
                  + " && chmod 700 /tmp/standby && exec postgres -D /tmp/standby")
          .withExposedPorts(5432)
          .waitingFor(
              Wait.forLogMessage(".*ready to accept read-only connections.*", 1)
                  .withStartupTimeout(Duration.ofMinutes(2)));

  static {
    PRIMARY.start();
    REPLICA.dependsOn(PRIMARY).start();
  }

  /** What the tests call: reads marked for a replica, and the same unmarked. */
  static class Reads {

    private final JdbcTemplate jdbc;

    Reads(JdbcTemplate jdbc) {
      this.jdbc = jdbc;
    }

    @ReplicaRead
    public boolean onAReplica() {
      return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_is_in_recovery()", Boolean.class));
    }

    @ReplicaRead
    public List<String> notes() {
      return jdbc.queryForList("SELECT text FROM notes ORDER BY id", String.class);
    }

    @ReplicaRead(ownWrites = false)
    public List<String> olderNotes() {
      return jdbc.queryForList("SELECT text FROM notes ORDER BY id", String.class);
    }

    @Transactional(readOnly = true)
    public boolean unmarkedOnAReplica() {
      return Boolean.TRUE.equals(jdbc.queryForObject("SELECT pg_is_in_recovery()", Boolean.class));
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class Setup {

    @Bean
    MeterRegistry meters() {
      return new SimpleMeterRegistry();
    }

    @Bean
    Reads reads(JdbcTemplate jdbc) {
      return new Reads(jdbc);
    }
  }

  private final ApplicationContextRunner context =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  PlatformDataSourceAutoConfiguration.class,
                  DataSourceAutoConfiguration.class,
                  DataSourceTransactionManagerAutoConfiguration.class,
                  TransactionAutoConfiguration.class,
                  JdbcTemplateAutoConfiguration.class,
                  AopAutoConfiguration.class))
          .withUserConfiguration(Setup.class)
          .withPropertyValues(
              "spring.application.name=replica-test",
              "spring.datasource.url=" + PRIMARY.getJdbcUrl(),
              "spring.datasource.username=test",
              "spring.datasource.password=test",
              "platform.redis.enabled=false",
              "platform.datasource.read-replicas.hosts="
                  + REPLICA.getHost()
                  + ":"
                  + REPLICA.getMappedPort(5432),
              "platform.datasource.read-replicas.max-lag=500ms",
              "platform.datasource.read-replicas.check-interval=100ms");

  @AfterEach
  void signOut() throws SQLException {
    SecurityContextHolder.clearContext();
    try (var replica = replicaConnection();
        var statement = replica.createStatement()) {
      statement.execute("SELECT pg_wal_replay_resume()");
    }
  }

  private static java.sql.Connection replicaConnection() throws SQLException {
    var url =
        "jdbc:postgresql://" + REPLICA.getHost() + ":" + REPLICA.getMappedPort(5432) + "/test";
    return DriverManager.getConnection(url, "test", "test");
  }

  private static void pauseReplay() throws SQLException {
    try (var replica = replicaConnection();
        var statement = replica.createStatement()) {
      statement.execute("SELECT pg_wal_replay_pause()");
    }
  }

  private static void awaitReplicaUsable(AssertableApplicationContext app) {
    var reads = app.getBean(Reads.class);
    await().atMost(Duration.ofSeconds(30)).until(reads::onAReplica);
  }

  private static void signIn(String user) {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken(user, "n/a", List.of()));
  }

  private static void write(AssertableApplicationContext app, String text) {
    var jdbc = app.getBean(JdbcTemplate.class);
    app.getBean(TransactionTemplate.class)
        .executeWithoutResult(
            status -> {
              jdbc.execute(
                  "CREATE TABLE IF NOT EXISTS notes (id BIGSERIAL PRIMARY KEY, text TEXT)");
              jdbc.update("INSERT INTO notes (text) VALUES (?)", text);
            });
  }

  private static double reads(AssertableApplicationContext app, String target, String reason) {
    var counter =
        app.getBean(MeterRegistry.class)
            .find("platform.db.reads")
            .tag("target", target)
            .tag("reason", reason)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void markedReadsGoToTheReplicaAndEverythingElseToThePrimary() {
    context.run(
        app -> {
          assertThat(app).hasNotFailed();
          awaitReplicaUsable(app);
          var reads = app.getBean(Reads.class);

          assertThat(reads.onAReplica()).isTrue();
          assertThat(reads.unmarkedOnAReplica()).isFalse();
          assertThat(
                  app.getBean(JdbcTemplate.class)
                      .queryForObject("SELECT pg_is_in_recovery()", Boolean.class))
              .isFalse();
          assertThat(app.getBean(ReplicaRoutingDataSource.class).pools())
              .hasSize(2)
              .last()
              .extracting(HikariDataSource::getPoolName)
              .isEqualTo("replica-test-replica-1");
          assertThat(
                  app.getBean(MeterRegistry.class)
                      .get("platform.db.replica.lag")
                      .tag("replica", "replica-1")
                      .gauge()
                      .value())
              .isLessThan(0.5);
        });
  }

  @Test
  void aCallerReadsTheirOwnWriteEvenWhileTheReplicaLacksIt() {
    // A lag allowed long enough for the replica to stay usable for others throughout
    context
        .withPropertyValues("platform.datasource.read-replicas.max-lag=30s")
        .run(
            app -> {
              awaitReplicaUsable(app);
              var reads = app.getBean(Reads.class);
              write(app, "before");
              await().atMost(Duration.ofSeconds(10)).until(() -> reads.notes().contains("before"));
              pauseReplay();

              signIn("alice");
              write(app, "alice's");

              // The replica is within max-lag, but it lacks alice's write: the primary answers
              assertThat(reads.notes()).contains("alice's");
              assertThat(reads(app, "primary", "read-your-writes")).isPositive();

              // A read that does not need her writes comes from the replica, without her row
              assertThat(reads.olderNotes()).contains("before").doesNotContain("alice's");

              // bob wrote nothing; the replica serves him too
              signIn("bob");
              assertThat(reads.onAReplica()).isTrue();
              assertThat(reads.notes()).contains("before").doesNotContain("alice's");
            });
  }

  @Test
  void aReplicaFurtherBehindThanMaxLagGetsNoReads() {
    context.run(
        app -> {
          awaitReplicaUsable(app);
          var reads = app.getBean(Reads.class);
          pauseReplay();
          write(app, "while paused");

          await().atMost(Duration.ofSeconds(10)).until(() -> !reads.onAReplica());
          assertThat(reads.notes()).contains("while paused");
          assertThat(reads(app, "primary", "no-replica")).isPositive();
          assertThat(
                  app.getBean(MeterRegistry.class)
                      .get("platform.db.replica.lag")
                      .tag("replica", "replica-1")
                      .gauge()
                      .value())
              .isGreaterThan(0.5);

          try (var replica = replicaConnection();
              var statement = replica.createStatement()) {
            statement.execute("SELECT pg_wal_replay_resume()");
          }
          awaitReplicaUsable(app);
        });
  }

  @Test
  void migrationsAndPlainQueriesKeepToThePrimary() {
    context.run(
        app -> {
          var dataSource = app.getBean(DataSource.class);
          try (var connection = dataSource.getConnection();
              var statement = connection.createStatement();
              var row = statement.executeQuery("SELECT pg_is_in_recovery()")) {
            row.next();
            assertThat(row.getBoolean(1)).isFalse();
          }
          assertThat(dataSource.isWrapperFor(ReplicaRoutingDataSource.class)).isTrue();
        });
  }

  @Test
  void withoutReplicasNothingChanges() {
    context
        .withPropertyValues("platform.datasource.read-replicas.hosts=")
        .run(
            app -> {
              assertThat(app).doesNotHaveBean(ReplicaRoutingDataSource.class);
              assertThat(app.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
              assertThat(app.getBean(Reads.class).onAReplica()).isFalse();
            });
  }
}
