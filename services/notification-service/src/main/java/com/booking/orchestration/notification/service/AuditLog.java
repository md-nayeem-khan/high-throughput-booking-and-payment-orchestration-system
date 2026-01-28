package com.booking.orchestration.notification.service;

import java.sql.Timestamp;
import java.time.Clock;

import org.apache.avro.specific.SpecificRecordBase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.booking.orchestration.common.events.EventCodec;

import lombok.RequiredArgsConstructor;

/** The audit trail of the platform's events (`audit_log`); append-only. */
@Service
@RequiredArgsConstructor
public class AuditLog {

  private final JdbcTemplate jdbc;
  private final Clock clock;

  /**
   * @return whether the event was new; false for one recorded before
   * @throws IllegalArgumentException if the event has no usable id
   */
  public boolean record(String topic, String key, SpecificRecordBase event) {
    var eventId = EventFields.eventId(event);
    var added =
        jdbc.update(
            "INSERT INTO audit_log (event_id, topic, record_key, event_type, payload, occurred_at,"
                + " recorded_at) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?) ON CONFLICT (event_id) DO NOTHING",
            eventId,
            topic,
            key,
            event.getSchema().getName(),
            EventCodec.toJson(event),
            Timestamp.from(EventFields.occurredAt(event)),
            Timestamp.from(clock.instant()));
    return added == 1;
  }
}
