package com.booking.orchestration.common.vault;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.vault.VaultContainer;

/**
 * Database credentials from Vault: the service connects as a user Vault made, gets a new one when
 * the lease reaches its maximum lifetime, keeps working through the change, and every request for
 * credentials is in Vault's audit log.
 */
class VaultDatabaseCredentialsIT {

  private static final String TOKEN = "root";
  private static final Network NETWORK = Network.newNetwork();
  private static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:15-alpine").withNetwork(NETWORK).withNetworkAliases("db");
  private static final VaultContainer<?> VAULT =
      new VaultContainer<>("hashicorp/vault:1.15.6").withVaultToken(TOKEN).withNetwork(NETWORK);

  @SpringBootConfiguration
  @ImportAutoConfiguration({
    DataSourceAutoConfiguration.class,
    JdbcTemplateAutoConfiguration.class,
    PlatformVaultAutoConfiguration.class
  })
  static class App {}

  @BeforeAll
  static void start() throws Exception {
    POSTGRES.start();
    VAULT.start();
    vault("audit enable file file_path=/tmp/vault-audit.log");
    vault("secrets enable database");
    vault(
        "write database/config/test plugin_name=postgresql-database-plugin allowed_roles=app"
            + " connection_url='postgresql://{{username}}:{{password}}@db:5432/test?sslmode=disable'"
            + " username=test password=test");
    vault(
        "write database/roles/app db_name=test default_ttl=6s max_ttl=12s"
            + " creation_statements=\"CREATE ROLE \\\"{{name}}\\\" WITH LOGIN PASSWORD '{{password}}'"
            + " VALID UNTIL '{{expiration}}';\""
            // As infrastructure/vault/configure.sh: end the user's sessions, then drop it
            + " revocation_statements=\"SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
            + " WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \\\"{{name}}\\\";\"");
  }

  @AfterAll
  static void stop() {
    VAULT.stop();
    POSTGRES.stop();
    NETWORK.close();
  }

  private static void vault(String command) throws Exception {
    var result =
        VAULT.execInContainer(
            "sh",
            "-c",
            "VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN=" + TOKEN + " vault " + command);
    assertThat(result.getExitCode()).as(result.getStderr()).isZero();
  }

  @Test
  void connectsWithRotatingCredentialsAndAuditsTheirIssue() throws Exception {
    try (ConfigurableApplicationContext context = application()) {
      var jdbc = context.getBean(JdbcTemplate.class);
      Set<String> users = new HashSet<>();
      var first = currentUser(jdbc);
      assertThat(first).startsWith("v-token-app-").isNotEqualTo("test");
      users.add(first);

      // The lease cannot be renewed past 12 s: new credentials, and the pool moves to them
      Awaitility.await()
          .atMost(Duration.ofSeconds(60))
          .pollInterval(Duration.ofMillis(500))
          // A connection of the old user may end under a query when Vault revokes it
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                users.add(currentUser(jdbc));
                assertThat(users).hasSizeGreaterThan(1);
              });
      assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
    }
    var audit = VAULT.execInContainer("cat", "/tmp/vault-audit.log").getStdout();
    assertThat(audit).contains("database/creds/app");
  }

  private static String currentUser(JdbcTemplate jdbc) {
    return jdbc.queryForObject("SELECT session_user", String.class);
  }

  private static ConfigurableApplicationContext application() {
    return new SpringApplicationBuilder(App.class)
        .web(WebApplicationType.NONE)
        .properties(
            "spring.config.import=vault://",
            "spring.cloud.vault.enabled=true",
            "spring.cloud.vault.uri=" + VAULT.getHttpHostAddress(),
            "spring.cloud.vault.authentication=TOKEN",
            "spring.cloud.vault.token=" + TOKEN,
            "spring.cloud.vault.kv.enabled=false",
            "spring.cloud.vault.database.enabled=true",
            "spring.cloud.vault.database.role=app",
            "spring.cloud.vault.config.lifecycle.min-renewal=1s",
            "spring.cloud.vault.config.lifecycle.expiry-threshold=3s",
            "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "spring.datasource.hikari.max-lifetime=30000")
        .run();
  }
}
