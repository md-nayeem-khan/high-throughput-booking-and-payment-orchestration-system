package com.booking.orchestration.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Runs the real migrations. A violation aborts the transaction, so it ends each test. */
@JdbcTest
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Testcontainers
class SagaSchemaIT {

  @Container @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  @Autowired private JdbcTemplate jdbc;

  @Test
  void createsAllTables() {
    var tables =
        jdbc.queryForList(
            "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"
                + " AND tablename <> 'flyway_schema_history'",
            String.class);

    assertThat(tables)
        .containsExactlyInAnyOrder(
            "saga_instances", "saga_steps", "outbox", "processed_events", "job_cursors");
  }

  private static final String INSERT_SAGA =
      "INSERT INTO saga_instances (booking_id, payment_id, status, payload)"
          + " VALUES ('00000000-0000-0000-0000-000000000001', gen_random_uuid(), ?, '{}')";

  @Test
  void allowsNewSagaAfterCompensation() {
    jdbc.update(INSERT_SAGA, "COMPENSATED");

    assertThat(jdbc.update(INSERT_SAGA, "STARTED")).isOne();
  }

  @Test
  void manualReviewBlocksNewSaga() {
    jdbc.update(INSERT_SAGA, "MANUAL_REVIEW");

    assertRejected(INSERT_SAGA, "uq_saga_active_booking", "STARTED");
  }

  private void assertRejected(String sql, String constraint, Object... args) {
    assertThatThrownBy(() -> jdbc.update(sql, args)).hasMessageContaining(constraint);
  }
}
