package com.booking.orchestration.booking.domain;

public enum BookingStatus {
  QUEUED,
  PENDING_PAYMENT,
  CONFIRMED,
  COMPLETED,
  CANCELLED,
  EXPIRED
}
