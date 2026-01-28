package com.booking.orchestration.notification.service;

import java.time.ZoneOffset;

import org.apache.avro.specific.SpecificRecordBase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;

/**
 * Daily counts and sums per event type (`event_stats`). An event is counted once: its id goes into
 * `processed_events` in the transaction that adds it to the day's row.
 */
@Service
@RequiredArgsConstructor
public class EventStatistics {

  static final String CONSUMER = "analytics-service";

  private final JdbcTemplate jdbc;
  private final MeterRegistry meters;

  /**
   * @return whether the event was new; false for one counted before
   */
  @Transactional
  public boolean count(SpecificRecordBase event) {
    var eventId = EventFields.eventId(event);
    var fresh =
        jdbc.update(
            "INSERT INTO processed_events (event_id, consumer) VALUES (?, ?) ON CONFLICT DO NOTHING",
            eventId,
            CONSUMER);
    if (fresh == 0) {
      return false;
    }
    var type = event.getSchema().getName();
    var amount = EventFields.amountMinor(event);
    var day = EventFields.occurredAt(event).atZone(ZoneOffset.UTC).toLocalDate();
    jdbc.update(
        "INSERT INTO event_stats (day, event_type, events, amount_minor) VALUES (?, ?, 1, ?)"
            + " ON CONFLICT (day, event_type) DO UPDATE SET events = event_stats.events + 1,"
            + " amount_minor = event_stats.amount_minor + EXCLUDED.amount_minor",
        java.sql.Date.valueOf(day),
        type,
        amount);
    meters.counter("analytics.events", "type", type).increment();
    return true;
  }
}
