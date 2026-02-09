package com.booking.orchestration.common.events;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.apache.avro.specific.SpecificRecord;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The transactional outbox (ADR-008): an event is appended in the transaction that changes the
 * aggregate, and {@link EventOutboxRelay} sends it to Kafka later, so the event exists if and only
 * if the change committed. Call {@link #append} inside that transaction.
 */
public class EventOutbox {

  /** An event that has not been sent yet. */
  public record Pending(long id, String topic, String key, String type, String payload) {}

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public EventOutbox(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /**
   * @param eventId the event's own id: appending it twice stores it once
   * @param key what the record is keyed by; events with one key stay in order
   */
  public void append(
      UUID eventId, String topic, String aggregateType, String key, SpecificRecord event) {
    jdbc.update(
        "INSERT INTO outbox (event_id, aggregate_type, aggregate_id, event_type, topic, payload,"
            + " created_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) ON CONFLICT (event_id) DO NOTHING",
        eventId,
        aggregateType,
        key,
        EventCodec.typeOf(event),
        topic,
        EventCodec.toJson(event),
        Timestamp.from(clock.instant()));
  }

  public List<Pending> unpublished(int limit) {
    return jdbc.query(
        "SELECT id, topic, aggregate_id, event_type, payload::text FROM outbox"
            + " WHERE published_at IS NULL ORDER BY id LIMIT ?",
        (rs, row) ->
            new Pending(
                rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)),
        limit);
  }

  public void markPublished(long id) {
    jdbc.update(
        "UPDATE outbox SET published_at = ? WHERE id = ?", Timestamp.from(clock.instant()), id);
  }

  public long pendingCount() {
    var count =
        jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class);
    return count == null ? 0 : count;
  }

  /** Rows one purge statement deletes: short transactions, no long lock on the table. */
  static final int PURGE_BATCH = 5_000;

  /**
   * Deletes what was sent more than `days` days ago, {@link #PURGE_BATCH} rows at a time. Events
   * are sent in id order, so the oldest ids are the ones to go: each batch walks the primary key
   * from its start and stops after a batch, instead of scanning the whole table in one statement.
   */
  public int purgePublished(int days) {
    var before = Timestamp.from(clock.instant().minus(java.time.Duration.ofDays(days)));
    var removed = 0;
    int batch;
    do {
      batch =
          jdbc.update(
              "DELETE FROM outbox WHERE id IN (SELECT id FROM outbox WHERE published_at IS NOT NULL"
                  + " AND published_at < ? ORDER BY id LIMIT "
                  + PURGE_BATCH
                  + ")",
              before);
      removed += batch;
    } while (batch == PURGE_BATCH);
    return removed;
  }
}
