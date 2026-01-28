package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import com.booking.orchestration.events.InventoryReserved;

/** The outbox table of the services, on a real Postgres. */
class EventOutboxIT {

  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  static {
    POSTGRES.start();
  }

  private static final Instant NOW = Instant.parse("2026-01-28T12:00:00Z");

  private final JdbcTemplate jdbc =
      new JdbcTemplate(
          new DriverManagerDataSource(
              POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

  private EventOutbox outbox = new EventOutbox(jdbc, Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void freshTable() {
    jdbc.execute("DROP TABLE IF EXISTS outbox");
    jdbc.execute(
        """
        CREATE TABLE outbox (
            id             BIGSERIAL    PRIMARY KEY,
            event_id       UUID         NOT NULL UNIQUE,
            aggregate_type VARCHAR(50)  NOT NULL,
            aggregate_id   VARCHAR(100) NOT NULL,
            event_type     VARCHAR(100) NOT NULL,
            topic          VARCHAR(100) NOT NULL,
            payload        JSONB        NOT NULL,
            created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
            published_at   TIMESTAMPTZ
        )
        """);
  }

  private static InventoryReserved event(UUID id, String itemId) {
    return InventoryReserved.newBuilder()
        .setEventId(id.toString())
        .setOccurredAt(NOW)
        .setBookingId("b-" + id)
        .setItemId(itemId)
        .setQuantity(1)
        .setExpiresAt(NOW)
        .build();
  }

  @Test
  void eventsComeBackInTheOrderTheyWereAppendedAndAreDecodable() {
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    outbox.append(first, "inventory-events", "inventory", "item-1", event(first, "item-1"));
    outbox.append(second, "inventory-events", "inventory", "item-2", event(second, "item-2"));

    var pending = outbox.unpublished(10);

    assertThat(pending).extracting(EventOutbox.Pending::key).containsExactly("item-1", "item-2");
    assertThat(pending.get(0).topic()).isEqualTo("inventory-events");
    assertThat(EventCodec.fromJson(pending.get(0).type(), pending.get(0).payload()))
        .isEqualTo(event(first, "item-1"));
    assertThat(outbox.unpublished(1)).hasSize(1);
    assertThat(outbox.pendingCount()).isEqualTo(2);
  }

  @Test
  void anEventAppendedTwiceIsStoredOnce() {
    var id = UUID.randomUUID();
    outbox.append(id, "inventory-events", "inventory", "item-1", event(id, "item-1"));
    outbox.append(id, "inventory-events", "inventory", "item-1", event(id, "item-1"));

    assertThat(outbox.pendingCount()).isEqualTo(1);
  }

  @Test
  void aPublishedEventLeavesTheQueueAndIsPurgedAfterTheRetention() {
    var id = UUID.randomUUID();
    outbox.append(id, "inventory-events", "inventory", "item-1", event(id, "item-1"));
    var row = outbox.unpublished(1).get(0);

    outbox.markPublished(row.id());

    assertThat(outbox.unpublished(10)).isEmpty();
    assertThat(outbox.purgePublished(5)).isZero();
    var later = new EventOutbox(jdbc, Clock.fixed(NOW.plusSeconds(6 * 86_400L), ZoneOffset.UTC));
    assertThat(later.purgePublished(5)).isEqualTo(1);
  }
}
