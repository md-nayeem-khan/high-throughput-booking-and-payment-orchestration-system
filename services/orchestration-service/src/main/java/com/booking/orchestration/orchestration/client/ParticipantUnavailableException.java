package com.booking.orchestration.orchestration.client;

/** The participant did not answer, or answered that it has not decided: ask again later. */
public class ParticipantUnavailableException extends RuntimeException {

  public ParticipantUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
