package com.booking.orchestration.booking;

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
class BookingSchemaIT {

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
            "bookings", "booking_history", "idempotency_keys", "outbox", "processed_events");
  }

  private static final String INSERT_BOOKING =
      "INSERT INTO bookings (id, user_id, inventory_item_id, quantity, status, amount_minor,"
          + " expires_at) VALUES (?::uuid, 'u1', 'item-1', 1, ?, 100, now())";

  private static final String ID = "00000000-0000-0000-0000-000000000001";

  @Test
  void startsNewBookingsAtVersionZero() {
    jdbc.update(INSERT_BOOKING, ID, "PENDING_PAYMENT");

    assertThat(jdbc.queryForObject("SELECT version FROM bookings", Long.class)).isZero();
  }

  @Test
  void rejectsUnknownStatus() {
    assertRejected(INSERT_BOOKING, "chk_booking_status", ID, "PAID");
  }

  @Test
  void rejectsFourthPaymentAttempt() {
    jdbc.update(INSERT_BOOKING, ID, "PENDING_PAYMENT");

    assertRejected("UPDATE bookings SET payment_attempts = 4", "chk_booking_payment_attempts");
  }

  @Test
  void rejectsTwoHistoryRowsForOneVersion() {
    jdbc.update(INSERT_BOOKING, ID, "PENDING_PAYMENT");
    var insert =
        "INSERT INTO booking_history (booking_id, to_status, booking_version)"
            + " VALUES (?::uuid, 'PENDING_PAYMENT', 0)";
    jdbc.update(insert, ID);

    assertRejected(insert, "booking_history_booking_id_booking_version_key", ID);
  }

  private void assertRejected(String sql, String constraint, Object... args) {
    assertThatThrownBy(() -> jdbc.update(sql, args)).hasMessageContaining(constraint);
  }
}
