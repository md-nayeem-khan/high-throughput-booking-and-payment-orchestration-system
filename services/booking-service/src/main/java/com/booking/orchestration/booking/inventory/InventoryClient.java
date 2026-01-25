package com.booking.orchestration.booking.inventory;

import java.time.Instant;
import java.util.UUID;

/**
 * The holds kept by the inventory service. Both calls are idempotent per booking id, so either may
 * be repeated after an unclear outcome.
 */
public interface InventoryClient {

  /** What was held: the price per unit and the deadline to pay by. */
  record Hold(long unitPriceMinor, String currency, Instant expiresAt) {}

  enum ReleaseReason {
    USER_CANCELLED,
    COMPENSATION,
    EXPIRY
  }

  /**
   * Holds units of an item.
   *
   * @throws com.booking.orchestration.booking.error.BookingException SOLD_OUT, NOT_FOUND for an
   *     unknown item, or SERVICE_UNAVAILABLE if the outcome is unknown
   */
  Hold reserve(UUID bookingId, String itemId, int quantity);

  /** What is left of an item, as advice only. */
  record Availability(int available, boolean stale) {}

  /**
   * Looks up an item's availability for a caller, with their own `Authorization` header.
   *
   * @throws com.booking.orchestration.booking.error.BookingException SERVICE_UNAVAILABLE
   */
  Availability availability(String itemId, String authorization);

  void release(UUID bookingId, String itemId, ReleaseReason reason);
}
