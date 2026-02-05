package com.booking.orchestration.common.vault;

import java.sql.SQLException;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseEvent;
import org.springframework.vault.core.lease.event.SecretLeaseExpiredEvent;

import com.zaxxer.hikari.HikariDataSource;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps the connection pool on valid database credentials from Vault. Vault renews a lease until
 * its maximum lifetime; then the lease expires, new credentials are requested, and the pool uses
 * them for every new connection. Connections already open finish their work and are replaced, so
 * nothing fails while the credentials change. Vault drops the old user when its lease ends.
 */
@Slf4j
public class DatabaseCredentialRotation implements InitializingBean {

  private final SecretLeaseContainer leases;
  private final DataSource dataSource;
  private final String path;

  /**
   * @param path the credentials' path in Vault, for example database/creds/booking-service
   */
  public DatabaseCredentialRotation(
      SecretLeaseContainer leases, DataSource dataSource, String path) {
    this.leases = leases;
    this.dataSource = dataSource;
    this.path = path;
  }

  @Override
  public void afterPropertiesSet() {
    leases.addLeaseListener(this::onLeaseEvent);
  }

  void onLeaseEvent(SecretLeaseEvent event) {
    var secret = event.getSource();
    if (!path.equals(secret.getPath())) {
      return;
    }
    if (event instanceof SecretLeaseExpiredEvent
        && secret.getMode() == RequestedSecret.Mode.RENEW) {
      log.info("The database credentials at {} reached their maximum lifetime; rotating", path);
      leases.requestRotatingSecret(path);
    } else if (event instanceof SecretLeaseCreatedEvent created
        && secret.getMode() == RequestedSecret.Mode.ROTATE) {
      use(created.getSecrets());
    }
  }

  private void use(Map<String, Object> secrets) {
    var username = (String) secrets.get("username");
    var password = (String) secrets.get("password");
    try {
      var pool = dataSource.unwrap(HikariDataSource.class);
      var config = pool.getHikariConfigMXBean();
      config.setUsername(username);
      config.setPassword(password);
      var connections = pool.getHikariPoolMXBean();
      if (connections != null) {
        connections.softEvictConnections();
      }
      log.info("Database connections now use the user {}", username);
    } catch (SQLException e) {
      throw new IllegalStateException("The data source is not a Hikari pool", e);
    }
  }
}
