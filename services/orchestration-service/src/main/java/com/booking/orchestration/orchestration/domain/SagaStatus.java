package com.booking.orchestration.orchestration.domain;

import java.util.Set;

/** The states of the saga_instances CHECK constraint. */
public enum SagaStatus {
  STARTED,
  AUTHORIZING,
  CONFIRMING_INVENTORY,
  CONFIRMING_BOOKING,
  CAPTURING,
  COMPLETED,
  AUTH_FAILED,
  COMPENSATING,
  COMPENSATED,
  MANUAL_REVIEW;

  private static final Set<SagaStatus> FINISHED = Set.of(COMPLETED, AUTH_FAILED, COMPENSATED);

  /** Nothing more will happen to the saga. */
  public boolean isFinished() {
    return FINISHED.contains(this);
  }

  /** The saga is waiting for a person; the recovery sweep leaves it alone. */
  public boolean needsPerson() {
    return this == MANUAL_REVIEW;
  }

  /** From the pivot on, the saga only moves forward. */
  public boolean isPastPivot() {
    return this == CONFIRMING_BOOKING || this == CAPTURING;
  }

  /** The statuses of sagas that no longer drive their booking: done, or waiting for a person. */
  public static Set<SagaStatus> finishedOrWaiting() {
    return Set.of(COMPLETED, AUTH_FAILED, COMPENSATED, MANUAL_REVIEW);
  }

  /** The statuses the recovery sweep re-drives. */
  public static Set<SagaStatus> recoverable() {
    return Set.of(
        STARTED, AUTHORIZING, CONFIRMING_INVENTORY, CONFIRMING_BOOKING, CAPTURING, COMPENSATING);
  }
}
