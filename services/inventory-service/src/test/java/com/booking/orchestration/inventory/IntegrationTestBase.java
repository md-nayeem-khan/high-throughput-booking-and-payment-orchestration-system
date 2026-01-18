package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** The whole service on a real Postgres, with a stand-in identity provider. */
@SpringBootTest
@AutoConfigureMockMvc
abstract class IntegrationTestBase {

  // Started once and shared, so the cached application context stays valid across test classes
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
  static final TestIdentityProvider IDP = new TestIdentityProvider();

  static {
    POSTGRES.start();
    IDP.start();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("JWT_JWK_SET_URI", IDP::jwksUri);
    registry.add("JWT_ISSUER", () -> TestIdentityProvider.ISSUER);
  }

  @Autowired JdbcTemplate jdbc;

  /** An item of its own for each test, so that tests do not see each other's reservations. */
  final String item = "item-" + UUID.randomUUID();

  void createItem(int capacity) {
    jdbc.update(
        "INSERT INTO inventory (item_id, name, total_capacity, price_minor, event_date)"
            + " VALUES (?, 'Concert', ?, 250, '2026-06-01T18:00:00Z')",
        item,
        capacity);
  }

  void assertCounters(int capacity, int reserved, int sold) {
    var row =
        jdbc.queryForMap(
            "SELECT total_capacity, reserved, sold FROM inventory WHERE item_id = ?", item);
    assertThat(row)
        .containsEntry("total_capacity", capacity)
        .containsEntry("reserved", reserved)
        .containsEntry("sold", sold);
  }

  String statusOf(UUID bookingId) {
    return jdbc.queryForObject(
        "SELECT status FROM inventory_reservations WHERE booking_id = ?", String.class, bookingId);
  }
}
