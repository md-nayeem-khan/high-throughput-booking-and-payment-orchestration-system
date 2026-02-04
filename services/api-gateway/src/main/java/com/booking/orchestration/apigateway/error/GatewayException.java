package com.booking.orchestration.apigateway.error;

import lombok.Getter;

/** A failure the gateway answers itself, with an error code of the API contract. */
@Getter
public class GatewayException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final ErrorCode code;

  public GatewayException(ErrorCode code, String detail) {
    super(detail);
    this.code = code;
  }
}
