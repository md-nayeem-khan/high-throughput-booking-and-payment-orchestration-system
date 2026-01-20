package com.booking.orchestration.payment.gateway;

/** The gateway gave no answer: it timed out, was interrupted, or failed in transit. */
public class GatewayUnavailableException extends RuntimeException {

  public GatewayUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
