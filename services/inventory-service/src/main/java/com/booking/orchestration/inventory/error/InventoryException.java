package com.booking.orchestration.inventory.error;

import com.booking.orchestration.common.exception.BookingOrchestrationException;

import lombok.Getter;

/** A failure with a defined answer for the client. */
@Getter
public class InventoryException extends BookingOrchestrationException {

  private static final long serialVersionUID = 1L;

  private final ErrorCode code;

  public InventoryException(ErrorCode code, String detail) {
    super(detail);
    this.code = code;
  }
}
