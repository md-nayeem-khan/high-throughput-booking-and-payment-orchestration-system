package com.booking.orchestration.orchestration.client;

import java.util.Optional;
import java.util.UUID;

/** The Booking Service, as the saga uses it. */
public interface BookingClient {

  /** What the reconciliation needs to know of a booking. */
  record Booking(UUID bookingId, String status, String itemId) {}

  /** The booking, or nothing if the Booking Service does not know it. */
  Optional<Booking> find(UUID bookingId);

  /** Marks the booking as paid for; also when it already is. */
  void confirm(UUID bookingId);

  /** Ends an unpaid booking and frees its hold; also when it already ended. */
  void expire(UUID bookingId);
}
