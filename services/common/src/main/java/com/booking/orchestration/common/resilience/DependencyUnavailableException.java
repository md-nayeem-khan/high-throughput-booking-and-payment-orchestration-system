package com.booking.orchestration.common.resilience;

/** A call to a dependency timed out, was cut off, or could not be made. */
public class DependencyUnavailableException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public DependencyUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
