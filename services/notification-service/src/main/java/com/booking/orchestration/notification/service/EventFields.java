package com.booking.orchestration.notification.service;

import java.time.Instant;
import java.util.UUID;

import org.apache.avro.specific.SpecificRecordBase;

/** The fields every event of the platform has. */
final class EventFields {

  private EventFields() {}

  static UUID eventId(SpecificRecordBase event) {
    try {
      return UUID.fromString(String.valueOf(event.get("eventId")));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("The event has no usable id", e);
    }
  }

  static Instant occurredAt(SpecificRecordBase event) {
    return (Instant) event.get("occurredAt");
  }

  /** The money an event carries, or null if it carries none. */
  /** The amount in minor units; 0 for an event that carries none. */
  static long amountMinor(SpecificRecordBase event) {
    if (event.getSchema().getField("amountMinor") == null) {
      return 0L;
    }
    var amount = event.get("amountMinor");
    return amount == null ? 0L : ((Number) amount).longValue();
  }
}
