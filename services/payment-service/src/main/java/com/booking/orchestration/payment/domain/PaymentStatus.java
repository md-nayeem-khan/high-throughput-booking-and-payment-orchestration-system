package com.booking.orchestration.payment.domain;

/** The states of the payments table's CHECK constraint. */
public enum PaymentStatus {
  CREATED,
  AUTHORIZING,
  AUTHORIZED,
  /** The gateway did not say whether it authorized; the same key is safe to try again. */
  AUTH_UNKNOWN,
  DECLINED,
  FAILED,
  CAPTURING,
  CAPTURED,
  VOIDED,
  REFUNDED
}
