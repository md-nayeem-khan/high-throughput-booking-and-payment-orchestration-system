package com.booking.orchestration.booking.error;

import com.booking.orchestration.common.exception.BookingOrchestrationException;

import lombok.Getter;

/** A failure with a defined answer for the client. */
@Getter
public class BookingException extends BookingOrchestrationException {

  private static final long serialVersionUID = 1L;

  private final ErrorCode code;

  /** The booking as it is now, where the client should see why it was refused. */
  private final transient Object current;

  public BookingException(ErrorCode code, String detail) {
    super(detail);
    this.code = code;
    this.current = null;
  }

  public BookingException(ErrorCode code, String detail, Throwable cause) {
    super(detail, cause);
    this.code = code;
    this.current = null;
  }

  /** The same failure, showing the booking's current representation. */
  public BookingException(BookingException refusal, Object current) {
    super(refusal.getMessage(), refusal);
    this.code = refusal.code;
    this.current = current;
  }
}
