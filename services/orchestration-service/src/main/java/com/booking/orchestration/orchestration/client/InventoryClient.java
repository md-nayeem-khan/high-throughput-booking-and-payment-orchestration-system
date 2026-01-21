package com.booking.orchestration.orchestration.client;

import java.util.UUID;

/** The Inventory Service, as the saga uses it. */
public interface InventoryClient {

  /** Sells the units of the hold (the pivot). Rejected when the hold is gone. */
  void confirm(String itemId, UUID bookingId);

  /** Frees the units of the hold; nothing happens when there is nothing to free. */
  void release(String itemId, UUID bookingId);
}
