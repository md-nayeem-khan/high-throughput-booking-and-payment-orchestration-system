package com.booking.orchestration.inventory.service;

import java.util.Collection;
import java.util.List;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.datasource.ReplicaRead;
import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.domain.InventoryRepository;

/**
 * The reads of the cache warming, which a read replica may serve. What they return goes into the
 * cache by version, so a replica a moment behind cannot replace a newer state (TieredCache.prime).
 */
@Component
public class ItemReads {

  private final InventoryRepository items;

  ItemReads(InventoryRepository items) {
    this.items = items;
  }

  /** The busiest items by bookings (the item_popularity view). */
  @ReplicaRead(ownWrites = false)
  public List<Inventory> mostBooked(int limit) {
    return items.mostBooked(limit);
  }

  @ReplicaRead(ownWrites = false)
  public List<Inventory> byIds(Collection<String> itemIds) {
    return items.findAllById(itemIds);
  }
}
