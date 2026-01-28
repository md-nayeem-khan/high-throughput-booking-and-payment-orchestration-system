package com.booking.orchestration.notification;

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
class NotificationSchemaIT {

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
            "notifications", "notification_log", "processed_events", "audit_log", "event_stats");
  }

  private static final String INSERT_NOTIFICATION =
      "INSERT INTO notifications (event_id, user_id, booking_id, type, channel, recipient,"
          + " payload) VALUES ('00000000-0000-0000-0000-000000000001', 'u1', gen_random_uuid(),"
          + " 'BOOKING_CONFIRMED', ?, 'user@example.com', '{}')";

  @Test
  void allowsOneMessagePerChannelForAnEvent() {
    jdbc.update(INSERT_NOTIFICATION, "EMAIL");

    assertThat(jdbc.update(INSERT_NOTIFICATION, "SMS")).isOne();
  }

  @Test
  void rejectsDuplicateMessage() {
    jdbc.update(INSERT_NOTIFICATION, "EMAIL");

    assertRejected(INSERT_NOTIFICATION, "notifications_event_id_channel_key", "EMAIL");
  }

  private void assertRejected(String sql, String constraint, Object... args) {
    assertThatThrownBy(() -> jdbc.update(sql, args)).hasMessageContaining(constraint);
  }
}
