package com.booking.orchestration.booking.error;

import java.net.URI;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

/** Builds RFC 7807 responses in the shape docs/api-contract.md defines. */
public final class Problems {

  private static final String TYPE_PREFIX = "https://api.example.com/errors/";

  private Problems() {}

  public static ProblemDetail of(ErrorCode code, String detail, HttpServletRequest request) {
    var problem = ProblemDetail.forStatusAndDetail(code.getStatus(), detail);
    problem.setType(URI.create(TYPE_PREFIX + code.slug()));
    problem.setTitle(code.getTitle());
    problem.setInstance(URI.create(request.getRequestURI()));
    problem.setProperty("code", code.name());
    problem.setProperty("requestId", request.getHeader("X-Request-Id"));
    problem.setProperty("retryable", code.isRetryable());
    return problem;
  }

  public static ProblemDetail of(BookingException e, HttpServletRequest request) {
    var problem = of(e.getCode(), e.getMessage(), request);
    if (e.getCurrent() != null) {
      problem.setProperty("booking", e.getCurrent());
    }
    return problem;
  }

  public static ResponseEntity<Object> response(
      ErrorCode code, String detail, HttpServletRequest request) {
    var response =
        ResponseEntity.status(code.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
    if (code.getRetryAfterSeconds() > 0) {
      response.header(HttpHeaders.RETRY_AFTER, Integer.toString(code.getRetryAfterSeconds()));
    }
    return response.body(of(code, detail, request));
  }
}
