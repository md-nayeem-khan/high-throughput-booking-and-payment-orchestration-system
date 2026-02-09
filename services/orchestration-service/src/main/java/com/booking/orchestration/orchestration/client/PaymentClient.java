package com.booking.orchestration.orchestration.client;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The Payment Service, as the saga uses it. Every call is idempotent under its key. */
public interface PaymentClient {

  /**
   * @param status the payment's status, as the Payment Service names it
   */
  record Payment(UUID paymentId, String status) {}

  /** A payment whose money was taken, when it last changed. */
  record CapturedPayment(
      UUID paymentId, UUID bookingId, long amountMinor, String currency, Instant updatedAt) {

    /** The position of this payment in the list. */
    public Position position() {
      return new Position(updatedAt, paymentId);
    }
  }

  /** A place in the list of captured payments, which is in (updatedAt, paymentId) order. */
  record Position(Instant updatedAt, UUID paymentId) implements Comparable<Position> {

    @Override
    public int compareTo(Position other) {
      var byTime = updatedAt.compareTo(other.updatedAt);
      return byTime != 0 ? byTime : paymentId.compareTo(other.paymentId);
    }
  }

  /**
   * The payments captured more than `olderThan` ago, oldest first, after `after` (from the oldest
   * if it is null).
   */
  List<CapturedPayment> capturedAfter(Duration olderThan, Position after, int limit);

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
