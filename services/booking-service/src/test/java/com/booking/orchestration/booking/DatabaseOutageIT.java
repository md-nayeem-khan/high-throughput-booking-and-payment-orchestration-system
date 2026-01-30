package com.booking.orchestration.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.DriverManager;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

/**
 * The database cannot answer in time: another transaction holds the bookings table, and a statement
 * gives up waiting for it after one second. The caller gets a 503 that tells it to retry, nothing
 * is stored, and the same request works once the database is free again.
 */
@TestPropertySource(
    properties = "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '1s'")
class DatabaseOutageIT extends IntegrationTestBase {

  @Test
  void aDatabaseThatCannotAnswerGivesA503AndTheRequestCanBeRetried() throws Exception {
    var before = bookingCount();

    try (var blocker =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("LOCK TABLE bookings IN ACCESS EXCLUSIVE MODE");
      }

      create("outage", "item-1", 1)
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
          .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

      blocker.rollback();
    }

    assertThat(bookingCount()).isEqualTo(before);
    create("outage", "item-1", 1).andExpect(status().isCreated());
    assertThat(bookingCount()).isEqualTo(before + 1);
  }

  private long bookingCount() {
    return jdbc.queryForObject("SELECT count(*) FROM bookings", Long.class);
  }
}
