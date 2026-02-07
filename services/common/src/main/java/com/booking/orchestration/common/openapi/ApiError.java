package com.booking.orchestration.common.openapi;

import java.util.Locale;
import java.util.Optional;

/**
 * Every error code of docs/api-contract.md, for the API documents: the services keep their own
 * enums, this is what a client may see from any of them.
 */
public enum ApiError {
  VALIDATION_FAILED(400, "Invalid request", false, "quantity must be greater than 0"),
  IDEMPOTENCY_KEY_REQUIRED(
      400, "Idempotency key required", false, "Send an Idempotency-Key header."),
  UNAUTHENTICATED(401, "Authentication required", false, "A bearer token is required."),
  FORBIDDEN(403, "Not allowed", false, "Your role does not allow this."),
  NOT_FOUND(404, "Resource not found", false, "No booking 0b6f6e5e-… was found."),
  SOLD_OUT(409, "Insufficient inventory", false, "Requested 2 units of concert-2026; 0 available."),
  INVALID_STATE(409, "Invalid state", false, "The booking is CONFIRMED, not PENDING_PAYMENT."),
  REQUEST_IN_PROGRESS(
      409, "Request in progress", true, "A request with this key is still running; retry later."),
  PAYMENT_IN_PROGRESS(
      409, "Payment in progress", false, "A payment attempt for this booking is in flight."),
  HOLD_LIMIT_EXCEEDED(409, "Hold limit reached", false, "You already hold 3 bookings."),
  PRECONDITION_FAILED(412, "Booking has changed", false, "If-Match names version 3; it is 4."),
  IDEMPOTENCY_KEY_MISMATCH(
      422, "Idempotency key reused", false, "This key was used for a different request."),
  RATE_LIMITED(429, "Too many requests", true, "Rate limit exceeded; retry after 12 seconds."),
  INTERNAL_ERROR(500, "Internal error", true, "An unexpected error occurred."),
  SERVICE_UNAVAILABLE(503, "Service unavailable", true, "The service is busy; try again shortly.");

  private final int status;
  private final String title;
  private final boolean retryable;
  private final String exampleDetail;

  ApiError(int status, String title, boolean retryable, String exampleDetail) {
    this.status = status;
    this.title = title;
    this.retryable = retryable;
    this.exampleDetail = exampleDetail;
  }

  public int status() {
    return status;
  }

  public String title() {
    return title;
  }

  public boolean retryable() {
    return retryable;
  }

  public String exampleDetail() {
    return exampleDetail;
  }

  /** The {@code type} URI of the problem. */
  public String type() {
    return "https://api.example.com/errors/" + name().toLowerCase(Locale.ROOT).replace('_', '-');
  }

  public static Optional<ApiError> named(String code) {
    for (var error : values()) {
      if (error.name().equals(code)) {
        return Optional.of(error);
      }
    }
    return Optional.empty();
  }

  /** The usual code of a status, for a response that names none. */
  public static Optional<ApiError> forStatus(int status) {
    for (var error : values()) {
      if (error.status == status) {
        return Optional.of(error);
      }
    }
    return Optional.empty();
  }
}
