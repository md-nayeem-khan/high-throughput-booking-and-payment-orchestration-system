package com.booking.orchestration.common.exception;

/** Base exception for all booking orchestration system exceptions */
public class BookingOrchestrationException extends RuntimeException {

  public BookingOrchestrationException(String message) {
    super(message);
  }

  public BookingOrchestrationException(String message, Throwable cause) {
    super(message, cause);
  }
}
