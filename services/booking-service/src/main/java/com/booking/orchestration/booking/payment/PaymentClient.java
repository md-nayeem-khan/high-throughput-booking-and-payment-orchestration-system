package com.booking.orchestration.booking.payment;

import java.util.UUID;

/** The Payment Service, as far as bookings need it: refunds. */
public interface PaymentClient {

  /** Where a refund stands. */
  enum Refund {
    /** The money is back with the customer. */
    REFUNDED,
    /** The payment gateway has not confirmed yet; asking again is safe. */
    PENDING
  }

  /**
   * Gives back the captured payment of a booking. Idempotent per booking: asking again never
   * refunds twice, and answers REFUNDED once it is done.
   *
   * @throws com.booking.orchestration.booking.error.BookingException INVALID_STATE if the booking
   *     has no captured payment, SERVICE_UNAVAILABLE if the Payment Service cannot be asked
   */
  Refund refund(UUID bookingId);
}
