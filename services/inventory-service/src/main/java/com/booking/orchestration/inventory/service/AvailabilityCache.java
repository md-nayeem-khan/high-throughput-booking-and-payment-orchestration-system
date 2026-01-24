package com.booking.orchestration.inventory.service;

import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.cache.CacheWarmer;
import com.booking.orchestration.common.cache.Lookup;
import com.booking.orchestration.common.cache.TieredCache;
import com.booking.orchestration.common.cache.TieredCaches;
import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.domain.InventoryRepository;
import com.booking.orchestration.inventory.error.InventoryException;

import lombok.extern.slf4j.Slf4j;

/**
 * The availability shown for each item. Every change to an item writes its new state through, so a
 * read is rarely older than the change that preceded it; the TTLs only bound how long a missed
 * change can show. When the database is down, the last known state is served, marked as stale.
 */
@Slf4j
@Component
public class AvailabilityCache implements CacheWarmer {

  static final String NAME = "inventory-availability";

  private final TieredCache<ItemSnapshot> cache;
  private final InventoryRepository items;

  AvailabilityCache(TieredCaches caches, InventoryRepository items) {
    this.cache = caches.create(NAME, ItemSnapshot.class, ItemSnapshot::version);
    this.items = items;
  }

  /** The item's availability, from the cache or else from {@code source}. */
  public Lookup<ItemSnapshot> lookup(String itemId, Supplier<Inventory> source) {
    return cache.lookup(
        itemId,
        () -> ItemSnapshot.of(source.get()),
        // A missing item is an answer; only a failure to ask is worth a stale one
        failure -> !(failure instanceof InventoryException));
  }

  /** Writes the state of an item through to the cache. It never fails the change it follows. */
  public void refresh(Inventory item) {
    try {
      cache.put(item.getItemId(), ItemSnapshot.of(item));
    } catch (RuntimeException e) {
      log.warn(
          "Could not refresh the cached availability of {}: {}", item.getItemId(), e.toString());
    }
  }

  /** Reads the item and writes it through; for changes that do not return the item. */
  void refresh(String itemId) {
    try {
      items.findById(itemId).ifPresent(this::refresh);
    } catch (RuntimeException e) {
      log.warn("Could not refresh the cached availability of {}: {}", itemId, e.toString());
    }
  }

  TieredCache<ItemSnapshot> tiered() {
    return cache;
  }

  @Override
  public String cache() {
    return NAME;
  }

  @Override
  public int warm(int limit) {
    var top = items.mostBooked(limit);
    top.forEach(this::refresh);
    return top.size();
  }
}
