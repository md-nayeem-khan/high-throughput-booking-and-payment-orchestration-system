package com.booking.orchestration.booking.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

/** An opaque position in a user's history: the last booking of the previous page. */
record BookingCursor(Instant createdAt, UUID id) {

  static String after(Booking booking) {
    var text = booking.getCreatedAt() + "|" + booking.getId();
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  static BookingCursor parse(String cursor) {
    try {
      var text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
      var separator = text.indexOf('|');
      if (separator < 0) {
        throw invalid(null);
      }
      return new BookingCursor(
          Instant.parse(text.substring(0, separator)),
          UUID.fromString(text.substring(separator + 1)));
    } catch (IllegalArgumentException | DateTimeParseException e) {
      throw invalid(e);
    }
  }

  private static BookingException invalid(Throwable cause) {
    return new BookingException(ErrorCode.VALIDATION_FAILED, "Invalid cursor.", cause);
  }
}
