package com.booking.orchestration.payment.error;

import java.util.Locale;

import org.springframework.http.HttpStatus;

import lombok.Getter;

/** The error codes of docs/api-contract.md that this service returns. */
@Getter
public enum ErrorCode {
  VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Invalid request"),
  IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency key required"),
  NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
  INVALID_STATE(HttpStatus.CONFLICT, "Invalid payment state"),
  REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "Request in progress", true, 2),
  PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT, "Payment in progress"),
  IDEMPOTENCY_KEY_MISMATCH(HttpStatus.UNPROCESSABLE_ENTITY, "Idempotency key reused"),
  INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error", true, 0),
  SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable", true, 5);

  private final HttpStatus status;
  private final String title;
  private final boolean retryable;
  private final int retryAfterSeconds;

  ErrorCode(HttpStatus status, String title) {
    this(status, title, false, 0);
  }

  ErrorCode(HttpStatus status, String title, boolean retryable, int retryAfterSeconds) {
    this.status = status;
    this.title = title;
    this.retryable = retryable;
    this.retryAfterSeconds = retryAfterSeconds;
  }

  String slug() {
    return name().toLowerCase(Locale.ROOT).replace('_', '-');
  }
}
