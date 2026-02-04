package com.booking.orchestration.apigateway.error;

import java.util.Locale;

import org.springframework.http.HttpStatus;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** The error codes of docs/api-contract.md that the gateway itself can return. */
@Getter
@RequiredArgsConstructor
public enum ErrorCode {
  VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Invalid request", false),
  IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency key required", false),
  UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "Authentication required", false),
  FORBIDDEN(HttpStatus.FORBIDDEN, "Not allowed", false),
  NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found", false),
  RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Too many requests", true),
  INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error", true),
  SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable", true);

  private final HttpStatus status;
  private final String title;
  private final boolean retryable;

  String slug() {
    return name().toLowerCase(Locale.ROOT).replace('_', '-');
  }
}
