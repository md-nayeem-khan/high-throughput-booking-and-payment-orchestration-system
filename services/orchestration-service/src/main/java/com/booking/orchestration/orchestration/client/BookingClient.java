package com.booking.orchestration.orchestration.client;

import java.util.UUID;

/** The Booking Service, as the saga uses it. */
public interface BookingClient {

  /** Marks the booking as paid for; also when it already is. */
  void confirm(UUID bookingId);

  /** Ends an unpaid booking and frees its hold; also when it already ended. */
  void expire(UUID bookingId);
}
