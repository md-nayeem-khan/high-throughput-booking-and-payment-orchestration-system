package com.booking.orchestration.payment.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;

class ApiExceptionHandlerTest {

  private final ApiExceptionHandler handler = new ApiExceptionHandler();
  private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/x");

  @Test
  void asksToTryAgainWhenAPaymentKeepsChanging() {
    var response = handler.conflict(request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
  }

  @Test
  void hidesTheCauseOfUnexpectedFailures() {
    var response = handler.unexpected(new IllegalStateException("secret"), request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(String.valueOf(response.getBody())).doesNotContain("secret");
  }

  @Test
  void mapsOtherMvcFailuresByTheirStatus() {
    var web = new ServletWebRequest(request);
    var failure = new OptimisticLockingFailureException("x");

    var server =
        handler.handleExceptionInternal(
            failure, null, new HttpHeaders(), HttpStatus.BAD_GATEWAY, web);

    assertThat(server.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(String.valueOf(server.getBody())).contains("INTERNAL_ERROR");
  }
}
