package com.booking.orchestration.booking.error;

import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  @ExceptionHandler(BookingException.class)
  ResponseEntity<Object> booking(BookingException e, HttpServletRequest request) {
    var response = Problems.response(e.getCode(), e.getMessage(), request);
    return ResponseEntity.status(response.getStatusCode())
        .headers(response.getHeaders())
        .body(Problems.of(e, request));
  }

  @ExceptionHandler(OptimisticLockingFailureException.class)
  ResponseEntity<Object> conflict(HttpServletRequest request) {
    return Problems.response(
        ErrorCode.INVALID_STATE, "The booking changed at the same time; fetch it again.", request);
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Object> unexpected(Exception e, HttpServletRequest request) {
    log.error("Unhandled error", e);
    return Problems.response(ErrorCode.INTERNAL_ERROR, "An unexpected error occurred.", request);
  }

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException e,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    var detail =
        e.getBindingResult().getFieldErrors().stream()
            .map(error -> error.getField() + " " + error.getDefaultMessage())
            .sorted()
            .collect(Collectors.joining("; "));
    return Problems.response(ErrorCode.VALIDATION_FAILED, detail, servlet(request));
  }

  /** Everything Spring MVC rejects by itself: unreadable bodies, wrong types, unknown paths. */
  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception e, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
    var code =
        status.value() == 404
            ? ErrorCode.NOT_FOUND
            : status.is4xxClientError() ? ErrorCode.VALIDATION_FAILED : ErrorCode.INTERNAL_ERROR;
    var problem = Problems.of(code, "The request could not be processed.", servlet(request));
    problem.setStatus(status.value());
    return super.handleExceptionInternal(e, problem, headers, status, request);
  }

  private static HttpServletRequest servlet(WebRequest request) {
    return ((ServletWebRequest) request).getRequest();
  }
}
