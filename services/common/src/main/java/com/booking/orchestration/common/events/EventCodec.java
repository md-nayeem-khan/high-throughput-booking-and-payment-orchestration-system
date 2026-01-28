package com.booking.orchestration.common.events;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.apache.avro.specific.SpecificRecord;

/**
 * Events in the outbox are kept as Avro's JSON encoding: readable in the database, and checked
 * against the schema both when they are written and when they are sent.
 */
public final class EventCodec {

  private static final String EVENTS_PACKAGE = "com.booking.orchestration.events.";

  private EventCodec() {}

  public static String toJson(SpecificRecord event) {
    try {
      var out = new ByteArrayOutputStream();
      var encoder = EncoderFactory.get().jsonEncoder(event.getSchema(), out);
      new SpecificDatumWriter<SpecificRecord>(event.getSchema()).write(event, encoder);
      encoder.flush();
      return out.toString(StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * @param type the full name of the event's schema, as {@link #typeOf} gives it
   * @throws IllegalArgumentException if the type is not one of the platform's events
   */
  public static SpecificRecord fromJson(String type, String json) {
    var eventClass = classOf(type);
    try {
      var reader = new SpecificDatumReader<>(eventClass);
      var decoder = DecoderFactory.get().jsonDecoder(reader.getSchema(), json);
      return reader.read(null, decoder);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static String typeOf(SpecificRecord event) {
    return event.getSchema().getFullName();
  }

  private static Class<? extends SpecificRecord> classOf(String type) {
    if (type == null || !type.startsWith(EVENTS_PACKAGE)) {
      throw new IllegalArgumentException("Not an event type: " + type);
    }
    try {
      return Class.forName(type).asSubclass(SpecificRecord.class);
    } catch (ClassNotFoundException | ClassCastException e) {
      throw new IllegalArgumentException("Not an event type: " + type, e);
    }
  }
}
