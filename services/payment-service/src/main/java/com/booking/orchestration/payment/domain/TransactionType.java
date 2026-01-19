package com.booking.orchestration.payment.domain;

public enum TransactionType {
  AUTHORIZE,
  CAPTURE,
  VOID,
  REFUND
}
