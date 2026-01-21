package com.booking.orchestration.orchestration.outbox;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/**
 * The transactional outbox (ADR-008): an event is appended in the transaction that changes the
 * saga, and {@link OutboxRelay} sends it to Kafka later. Call {@link #append} inside a transaction.
 */
@Component
@RequiredArgsConstructor
public class Outbox {

  /** An event that has not been published yet. */
  public record Pending(long id, String topic, String key, String payload) {}

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final Clock clock;

  public void append(
      UUID eventId,
      String aggregateType,
      String aggregateId,
      String eventType,
      String topic,
      Object payload) {
    try {
      jdbc.update(
          "INSERT INTO outbox (event_id, aggregate_type, aggregate_id, event_type, topic, payload,"
              + " created_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?) ON CONFLICT (event_id) DO NOTHING",
          eventId,
          aggregateType,
          aggregateId,
          eventType,
          topic,
          json.writeValueAsString(payload),
          java.sql.Timestamp.from(clock.instant()));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  public List<Pending> unpublished(int limit) {
    return jdbc.query(
        "SELECT id, topic, aggregate_id, payload::text FROM outbox WHERE published_at IS NULL"
            + " ORDER BY id LIMIT ?",
        (rs, row) -> new Pending(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
        limit);
  }

  public void markPublished(long id) {
    jdbc.update(
        "UPDATE outbox SET published_at = ? WHERE id = ?",
        java.sql.Timestamp.from(clock.instant()),
        id);
  }
}
