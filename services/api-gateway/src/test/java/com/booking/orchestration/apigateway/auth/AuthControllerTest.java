package com.booking.orchestration.apigateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import com.booking.orchestration.apigateway.auth.AuthController.RefreshRequest;
import com.booking.orchestration.apigateway.auth.AuthController.TokenRequest;
import com.booking.orchestration.apigateway.error.ErrorCode;
import com.booking.orchestration.apigateway.error.GatewayException;

class AuthControllerTest {

  private static final TokenRequest PASSWORD =
      new TokenRequest(null, null, null, null, null, "alice", "pw");

  @Test
  void isNotFoundWhileNoIdentityProviderIsConfigured() {
    var controller = controller(new AuthProperties(null, null, null, null, true, Duration.ZERO));

    assertRefused(() -> controller.token(PASSWORD), ErrorCode.NOT_FOUND);
    assertRefused(() -> controller.refresh(new RefreshRequest("r")), ErrorCode.NOT_FOUND);
    assertRefused(() -> controller.logout(new RefreshRequest("r")), ErrorCode.NOT_FOUND);
  }

  @Test
  void refusesPasswordsUnlessTurnedOn() {
    var controller =
        controller(
            new AuthProperties("http://idp/token", null, "gw", "s", false, Duration.ofSeconds(1)));

    assertRefused(() -> controller.token(PASSWORD), ErrorCode.VALIDATION_FAILED);
    // Sign-out needs the revocation endpoint
    assertRefused(() -> controller.logout(new RefreshRequest("r")), ErrorCode.NOT_FOUND);
    assertRefused(
        () -> controller.token(new TokenRequest(null, null, null, "partner", null, null, null)),
        ErrorCode.VALIDATION_FAILED);
  }

  private static AuthController controller(AuthProperties properties) {
    return new AuthController(properties, WebClient.builder());
  }

  private static void assertRefused(Runnable call, ErrorCode code) {
    var refusal = catchThrowableOfType(call::run, GatewayException.class);
    assertThat(refusal.getCode()).isEqualTo(code);
  }
}
