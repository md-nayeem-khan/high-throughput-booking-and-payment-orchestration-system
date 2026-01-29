package com.booking.orchestration.orchestration.client;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** The Payment Service, as the saga uses it. Every call is idempotent under its key. */
public interface PaymentClient {

  /**
   * @param status the payment's status, as the Payment Service names it
   */
  record Payment(UUID paymentId, String status) {}

  /** A payment whose money was taken. */
  record CapturedPayment(UUID paymentId, UUID bookingId, long amountMinor, String currency) {}

  /** The payments captured more than `olderThan` ago, oldest first. */
  List<CapturedPayment> capturedBefore(Duration olderThan, int limit);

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
