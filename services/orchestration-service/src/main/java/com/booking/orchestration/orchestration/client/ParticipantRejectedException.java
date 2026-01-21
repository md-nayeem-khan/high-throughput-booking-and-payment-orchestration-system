package com.booking.orchestration.orchestration.client;

/** The participant answered no, and asking again will not change it. */
public class ParticipantRejectedException extends RuntimeException {

  private final int status;

  public ParticipantRejectedException(int status, String message, Throwable cause) {
    super(message, cause);
    this.status = status;
  }

  public int status() {
    return status;
  }
}
