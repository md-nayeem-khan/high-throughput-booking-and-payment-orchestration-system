package com.booking.orchestration.common.vault;

import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import com.zaxxer.hikari.HikariDataSource;

/** Rotates the database credentials a service gets from Vault (DatabaseCredentialRotation). */
@AutoConfiguration(
    after = DataSourceAutoConfiguration.class,
    afterName = "org.springframework.cloud.vault.config.VaultAutoConfiguration")
@ConditionalOnClass({SecretLeaseContainer.class, HikariDataSource.class})
@ConditionalOnProperty(
    name = {"spring.cloud.vault.enabled", "spring.cloud.vault.database.enabled"},
    havingValue = "true")
public class PlatformVaultAutoConfiguration {

  @Bean
  @ConditionalOnBean({SecretLeaseContainer.class, DataSource.class})
  DatabaseCredentialRotation databaseCredentialRotation(
      SecretLeaseContainer leases, DataSource dataSource, Environment environment) {
    var backend = environment.getProperty("spring.cloud.vault.database.backend", "database");
    var role = environment.getRequiredProperty("spring.cloud.vault.database.role", String.class);
    return new DatabaseCredentialRotation(leases, dataSource, backend + "/creds/" + role);
  }
}
