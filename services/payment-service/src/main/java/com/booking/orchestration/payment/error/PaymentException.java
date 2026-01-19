package com.booking.orchestration.payment.error;

import com.booking.orchestration.common.exception.BookingOrchestrationException;

import lombok.Getter;

/** A failure with a defined answer for the client. */
@Getter
public class PaymentException extends BookingOrchestrationException {

  private static final long serialVersionUID = 1L;

  private final ErrorCode code;

  public PaymentException(ErrorCode code, String detail) {
    super(detail);
    this.code = code;
  }

  public PaymentException(ErrorCode code, String detail, Throwable cause) {
    super(detail, cause);
    this.code = code;
  }
}
