package com.booking.orchestration.notification.domain;

import java.util.Optional;

/** The types of the notifications table's CHECK constraint, and the events that cause them. */
public enum NotificationType {
  BOOKING_CONFIRMED("BookingConfirmed"),
  BOOKING_CANCELLED("BookingCancelled"),
  PAYMENT_FAILED("PaymentFailed");

  private final String eventType;

  NotificationType(String eventType) {
    this.eventType = eventType;
  }

  public static Optional<NotificationType> forEvent(String eventType) {
    for (var type : values()) {
      if (type.eventType.equals(eventType)) {
        return Optional.of(type);
      }
    }
    return Optional.empty();
  }
}
