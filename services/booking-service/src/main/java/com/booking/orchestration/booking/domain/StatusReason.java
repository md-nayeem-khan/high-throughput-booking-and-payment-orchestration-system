package com.booking.orchestration.booking.domain;

public enum StatusReason {
  USER_CANCELLED,
  TIMEOUT,
  /** Unpaid for longer than the booking expiration job allows, before the hold itself ran out */
  STALE_PENDING,
  PAYMENT_ATTEMPTS_EXHAUSTED,
  QUEUE_TIMEOUT,
  SOLD_OUT,
  /** Support gave the money of a paid booking back */
  REFUNDED
}
