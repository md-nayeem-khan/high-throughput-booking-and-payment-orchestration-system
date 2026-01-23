package com.booking.orchestration.inventory.service;

import java.time.Instant;

import com.booking.orchestration.inventory.domain.Inventory;

/**
 * What the availability endpoint shows of an item, as it is cached. The version is the item's own,
 * so that an older read can never replace a newer one in the cache.
 */
public record ItemSnapshot(
    String itemId,
    int available,
    long priceMinor,
    String currency,
    Instant eventDate,
    long version) {

  static ItemSnapshot of(Inventory item) {
    return new ItemSnapshot(
        item.getItemId(),
        item.available(),
        item.getPriceMinor(),
        item.getCurrency(),
        item.getEventDate(),
        item.getVersion() == null ? 0 : item.getVersion());
  }
}
