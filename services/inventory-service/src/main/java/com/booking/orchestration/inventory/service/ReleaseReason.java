package com.booking.orchestration.inventory.service;

import com.booking.orchestration.inventory.domain.ReservationStatus;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Why a hold ends without a sale, and the status that leaves it in. */
@Getter
@RequiredArgsConstructor
public enum ReleaseReason {
  USER_CANCELLED(ReservationStatus.RELEASED),
  COMPENSATION(ReservationStatus.RELEASED),
  EXPIRY(ReservationStatus.EXPIRED);

  private final ReservationStatus outcome;
}
