package com.booking.orchestration.common.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.Lease;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseExpiredEvent;

import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

class DatabaseCredentialRotationTest {

  private static final String PATH = "database/creds/app";
  private static final Lease LEASE = Lease.of("lease-1", Duration.ofHours(1), true);
  private static final Map<String, Object> SECRETS = Map.of("username", "v-2", "password", "p-2");

  private final SecretLeaseContainer leases = mock(SecretLeaseContainer.class);

  @Test
  void listensOnceStarted() {
    new DatabaseCredentialRotation(leases, mock(DataSource.class), PATH).afterPropertiesSet();

    verify(leases).addLeaseListener(any());
  }

  @Test
  void asksForNewCredentialsWhenTheRenewableOnesExpire() {
    var rotation = new DatabaseCredentialRotation(leases, mock(DataSource.class), PATH);

    rotation.onLeaseEvent(new SecretLeaseExpiredEvent(RequestedSecret.renewable(PATH), LEASE));

    verify(leases).requestRotatingSecret(PATH);
  }

  @Test
  void movesThePoolToTheNewUser() throws SQLException {
    var pool = mock(HikariDataSource.class);
    var config = mock(HikariConfigMXBean.class);
    var connections = mock(HikariPoolMXBean.class);
    when(pool.unwrap(HikariDataSource.class)).thenReturn(pool);
    when(pool.getHikariConfigMXBean()).thenReturn(config);
    when(pool.getHikariPoolMXBean()).thenReturn(connections);

    new DatabaseCredentialRotation(leases, pool, PATH)
        .onLeaseEvent(new SecretLeaseCreatedEvent(RequestedSecret.rotating(PATH), LEASE, SECRETS));

    verify(config).setUsername("v-2");
    verify(config).setPassword("p-2");
    verify(connections).softEvictConnections();
  }

  @Test
  void aPoolNotYetStartedOnlyGetsTheNewUser() throws SQLException {
    var pool = mock(HikariDataSource.class);
    var config = mock(HikariConfigMXBean.class);
    when(pool.unwrap(HikariDataSource.class)).thenReturn(pool);
    when(pool.getHikariConfigMXBean()).thenReturn(config);

    new DatabaseCredentialRotation(leases, pool, PATH)
        .onLeaseEvent(new SecretLeaseCreatedEvent(RequestedSecret.rotating(PATH), LEASE, SECRETS));

    verify(config).setUsername("v-2");
  }

  @Test
  void ignoresOtherSecretsAndOtherModes() {
    var dataSource = mock(DataSource.class);
    var rotation = new DatabaseCredentialRotation(leases, dataSource, PATH);

    rotation.onLeaseEvent(
        new SecretLeaseExpiredEvent(RequestedSecret.renewable("database/creds/other"), LEASE));
    rotation.onLeaseEvent(new SecretLeaseExpiredEvent(RequestedSecret.rotating(PATH), LEASE));
    rotation.onLeaseEvent(
        new SecretLeaseCreatedEvent(RequestedSecret.renewable(PATH), LEASE, SECRETS));

    verify(leases, never()).requestRotatingSecret(any());
    verifyNoInteractions(dataSource);
  }

  @Test
  void refusesADataSourceThatIsNoHikariPool() throws SQLException {
    var dataSource = mock(DataSource.class);
    when(dataSource.unwrap(HikariDataSource.class)).thenThrow(new SQLException("not a pool"));
    var rotation = new DatabaseCredentialRotation(leases, dataSource, PATH);
    var created = new SecretLeaseCreatedEvent(RequestedSecret.rotating(PATH), LEASE, SECRETS);

    assertThatThrownBy(() -> rotation.onLeaseEvent(created))
        .isInstanceOf(IllegalStateException.class);
    assertThat(created.getSecrets()).containsKey("username");
  }
}
