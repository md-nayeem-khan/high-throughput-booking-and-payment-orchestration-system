package com.booking.orchestration.apigateway.error;

import java.io.IOException;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/** Turns failures inside the gateway, such as an unreachable service, into API errors. */
@Slf4j
@Component
@Order(-2) // before Spring Boot's handler, which is at -1
@RequiredArgsConstructor
class ApiErrorHandler implements ErrorWebExceptionHandler {

  private static final String RETRY_AFTER_SECONDS = "2";

  private final ApiErrorWriter errors;

  @Override
  public Mono<Void> handle(ServerWebExchange exchange, Throwable failure) {
    if (exchange.getResponse().isCommitted()) {
      return Mono.error(failure);
    }
    if (failure instanceof GatewayException e) {
      return errors.write(exchange, e.getCode(), e.getMessage());
    }
    var code = codeFor(failure);
    if (code == ErrorCode.SERVICE_UNAVAILABLE) {
      log.warn("Dependency unavailable", failure);
      exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
    } else if (code == ErrorCode.INTERNAL_ERROR) {
      log.error("Unexpected gateway failure", failure);
    }
    return errors.write(exchange, code, detailFor(code));
  }

  static ErrorCode codeFor(Throwable failure) {
    if (failure instanceof ResponseStatusException e) {
      var status = e.getStatusCode();
      if (status.isSameCodeAs(HttpStatus.NOT_FOUND)) {
        return ErrorCode.NOT_FOUND;
      }
      if (status.is4xxClientError()) {
        return ErrorCode.VALIDATION_FAILED;
      }
      // No healthy instance (503), or no answer in time (504)
      return status.isSameCodeAs(HttpStatus.INTERNAL_SERVER_ERROR)
          ? ErrorCode.INTERNAL_ERROR
          : ErrorCode.SERVICE_UNAVAILABLE;
    }
    // Connection failures, or signing keys that could not be fetched (wrapped by the JWT decoder)
    return failure instanceof AuthenticationServiceException
            || ExceptionUtils.indexOfType(failure, IOException.class) >= 0
            || ExceptionUtils.indexOfType(failure, WebClientException.class) >= 0
        ? ErrorCode.SERVICE_UNAVAILABLE
        : ErrorCode.INTERNAL_ERROR;
  }

  private static String detailFor(ErrorCode code) {
    return switch (code) {
      case NOT_FOUND -> "No such resource.";
      case VALIDATION_FAILED -> "The request could not be processed.";
      case SERVICE_UNAVAILABLE -> "A required service is not available. Retry later.";
      default -> "An unexpected error occurred.";
    };
  }
}
