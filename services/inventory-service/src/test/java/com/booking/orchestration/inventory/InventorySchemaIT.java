package com.booking.orchestration.inventory;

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
class InventorySchemaIT {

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
            "inventory", "inventory_reservations", "outbox", "processed_events");
  }

  private static final String INSERT_ITEM =
      "INSERT INTO inventory (item_id, name, total_capacity, price_minor, event_date)"
          + " VALUES ('item-1', 'Room', 2, 100, now())";

  private static final String INSERT_RESERVATION =
      "INSERT INTO inventory_reservations (item_id, booking_id, quantity, status, expires_at)"
          + " VALUES ('item-1', '00000000-0000-0000-0000-000000000001', 1, 'RESERVED', now())";

  @Test
  void rejectsOversell() {
    jdbc.update(INSERT_ITEM);
    jdbc.update("UPDATE inventory SET reserved = 1, sold = 1");

    assertRejected("UPDATE inventory SET reserved = 2", "chk_no_oversell");
  }

  @Test
  void rejectsSecondHoldForOneBooking() {
    jdbc.update(INSERT_ITEM);
    jdbc.update(INSERT_RESERVATION);

    assertRejected(INSERT_RESERVATION, "inventory_reservations_booking_id_key");
  }

  @Test
  void acceptsItemIdAsOutboxAggregate() {
    var inserted =
        jdbc.update(
            "INSERT INTO outbox (event_id, aggregate_type, aggregate_id, event_type, topic,"
                + " payload) VALUES (gen_random_uuid(), 'inventory', 'item-1',"
                + " 'InventoryReserved', 'inventory-events', '{}')");

    assertThat(inserted).isOne();
  }

  private void assertRejected(String sql, String constraint, Object... args) {
    assertThatThrownBy(() -> jdbc.update(sql, args)).hasMessageContaining(constraint);
  }
}
