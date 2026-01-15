package com.booking.orchestration.payment;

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
class PaymentSchemaIT {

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
            "payments",
            "payment_transactions",
            "webhook_events",
            "ledger_entries",
            "idempotency_keys",
            "outbox",
            "processed_events");
  }

  private static final String INSERT_PAYMENT =
      "INSERT INTO payments (booking_id, user_id, amount_minor, status)"
          + " VALUES ('00000000-0000-0000-0000-000000000001', 'u1', 100, ?)";

  private static final String INSERT_LEDGER_ENTRY =
      "INSERT INTO ledger_entries (txn_group, account, direction, amount_minor, currency,"
          + " payment_id, booking_id) VALUES (gen_random_uuid(), 'gateway_clearing', 'D', 100,"
          + " 'USD', gen_random_uuid(), gen_random_uuid())";

  @Test
  void allowsNewAttemptAfterDecline() {
    jdbc.update(INSERT_PAYMENT, "DECLINED");

    assertThat(jdbc.update(INSERT_PAYMENT, "CREATED")).isOne();
  }

  @Test
  void rejectsSecondLiveAttempt() {
    jdbc.update(INSERT_PAYMENT, "AUTH_UNKNOWN");

    assertRejected(INSERT_PAYMENT, "uq_payments_active", "CREATED");
  }

  @Test
  void rejectsLedgerUpdate() {
    jdbc.update(INSERT_LEDGER_ENTRY);

    assertRejected("UPDATE ledger_entries SET amount_minor = 1", "append-only");
  }

  @Test
  void rejectsLedgerDelete() {
    jdbc.update(INSERT_LEDGER_ENTRY);

    assertRejected("DELETE FROM ledger_entries", "append-only");
  }

  private void assertRejected(String sql, String constraint, Object... args) {
    assertThatThrownBy(() -> jdbc.update(sql, args)).hasMessageContaining(constraint);
  }
}
