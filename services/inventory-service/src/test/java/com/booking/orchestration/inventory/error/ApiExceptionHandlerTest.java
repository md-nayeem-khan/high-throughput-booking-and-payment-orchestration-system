package com.booking.orchestration.inventory.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;

class ApiExceptionHandlerTest {

  @Test
  void reportsARefusedRoleAsForbidden() {
    var response = new ApiExceptionHandler().forbidden(new MockHttpServletRequest());

    assertThat(response.getStatusCode().value()).isEqualTo(403);
    assertThat(((ProblemDetail) response.getBody()).getProperties())
        .containsEntry("code", "FORBIDDEN");
  }
}
