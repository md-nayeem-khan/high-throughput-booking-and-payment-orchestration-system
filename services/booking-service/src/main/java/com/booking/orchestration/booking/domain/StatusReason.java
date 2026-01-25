package com.booking.orchestration.booking.domain;

public enum StatusReason {
  USER_CANCELLED,
  TIMEOUT,
  PAYMENT_ATTEMPTS_EXHAUSTED,
  QUEUE_TIMEOUT,
  SOLD_OUT
}
