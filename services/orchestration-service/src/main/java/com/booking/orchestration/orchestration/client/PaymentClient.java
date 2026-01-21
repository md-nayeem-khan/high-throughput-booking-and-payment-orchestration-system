package com.booking.orchestration.orchestration.client;

import java.util.UUID;

/** The Payment Service, as the saga uses it. Every call is idempotent under its key. */
public interface PaymentClient {

  /**
   * @param status the payment's status, as the Payment Service names it
   */
  record Payment(UUID paymentId, String status) {}

  Payment authorize(
      String idempotencyKey,
      UUID bookingId,
      String userId,
      long amountMinor,
      String currency,
      String paymentToken);

  Payment capture(String idempotencyKey, UUID paymentId);

  Payment voidAuthorization(String idempotencyKey, UUID paymentId);

  Payment refund(String idempotencyKey, UUID paymentId);
}
