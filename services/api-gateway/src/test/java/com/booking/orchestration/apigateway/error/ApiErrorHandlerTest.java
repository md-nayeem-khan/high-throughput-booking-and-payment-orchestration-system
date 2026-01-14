package com.booking.orchestration.apigateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;

class ApiErrorHandlerTest {

  static Stream<Arguments> failures() {
    return Stream.of(
        Arguments.of(new ResponseStatusException(HttpStatus.NOT_FOUND), ErrorCode.NOT_FOUND),
        Arguments.of(
            new ResponseStatusException(HttpStatus.BAD_REQUEST), ErrorCode.VALIDATION_FAILED),
        Arguments.of(
            new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT), ErrorCode.SERVICE_UNAVAILABLE),
        Arguments.of(
            new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR),
            ErrorCode.INTERNAL_ERROR),
        Arguments.of(new IOException("reset"), ErrorCode.SERVICE_UNAVAILABLE),
        Arguments.of(new AuthenticationServiceException("no keys"), ErrorCode.SERVICE_UNAVAILABLE),
        Arguments.of(
            new IllegalStateException(
                "no keys", new WebClientResponseException(502, "", null, null, null)),
            ErrorCode.SERVICE_UNAVAILABLE),
        Arguments.of(new IllegalStateException("bug"), ErrorCode.INTERNAL_ERROR));
  }

  @ParameterizedTest
  @MethodSource("failures")
  void mapsFailuresToContractCodes(Throwable failure, ErrorCode expected) {
    assertThat(ApiErrorHandler.codeFor(failure)).isEqualTo(expected);
  }
}
