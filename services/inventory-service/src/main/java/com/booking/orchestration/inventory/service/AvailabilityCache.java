package com.booking.orchestration.inventory.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.cache.CacheWarmer;
import com.booking.orchestration.common.cache.Lookup;
import com.booking.orchestration.common.cache.TieredCache;
import com.booking.orchestration.common.cache.TieredCaches;
import com.booking.orchestration.common.jobs.JobMonitor;
import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.domain.InventoryRepository;
import com.booking.orchestration.inventory.error.InventoryException;

import lombok.extern.slf4j.Slf4j;

/**
 * The availability shown for each item. Every change to an item writes its new state through, so a
 * read is rarely older than the change that preceded it; the TTLs only bound how long a missed
 * change can show. When the database is down, the last known state is served, marked as stale.
 *
 * <p>Warming: at start, and then every {@code inventory.cache-warming.interval}, the items most
 * likely to be read next (DemandForecast, then the most booked) are loaded before they are asked
 * for; after the start, only those not cached or about to expire.
 */
@Slf4j
@Component
public class AvailabilityCache implements CacheWarmer {

  static final String NAME = "inventory-availability";
  static final String JOB = "cache-warming";

  /** Items per query of the warming. */
  private static final int BATCH = 500;

  private final TieredCache<ItemSnapshot> cache;
  private final InventoryRepository items;
  private final ItemReads reads;
  private final DemandForecast demand;
  private final JobMonitor jobs;
  private final int warmCount;
  private final Duration refreshAhead;

  AvailabilityCache(
      TieredCaches caches,
      InventoryRepository items,
      ItemReads reads,
      DemandForecast demand,
      JobMonitor jobs,
      @Value("${inventory.cache-warming.refresh-ahead:PT3M}") Duration refreshAhead) {
    this.cache = caches.create(NAME, ItemSnapshot.class, ItemSnapshot::version);
    this.items = items;
    this.reads = reads;
    this.demand = demand;
    this.jobs = jobs;
    this.warmCount = caches.properties().warmCount();
    this.refreshAhead = refreshAhead;
  }

  /** The item's availability, from the cache or else from {@code source}. */
  public Lookup<ItemSnapshot> lookup(String itemId, Supplier<Inventory> source) {
    demand.accessed(itemId);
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

  /** At start: loads all of the {@code limit} likeliest items. */
  @Override
  public int warm(int limit) {
    return load(limit, null);
  }

  /** Keeps the likeliest items cached: loads those missing or about to expire. */
  @Scheduled(
      fixedDelayString = "${inventory.cache-warming.interval:PT2M}",
      initialDelayString = "${inventory.cache-warming.interval:PT2M}")
  public void rewarm() {
    jobs.runCounting(JOB, () -> load(warmCount, refreshAhead));
  }

  /**
   * @param due with null, every item ranked; else only those expiring within it
   * @return how many items were put into the cache
   */
  int load(int limit, Duration due) {
    var popular = reads.mostBooked(limit);
    var known = new HashMap<String, Inventory>();
    popular.forEach(item -> known.put(item.getItemId(), item));
    // The forecast first: it knows what is read now, which bookings follow
    var ranked = new LinkedHashSet<String>(demand.top(limit));
    popular.forEach(item -> ranked.add(item.getItemId()));
    var candidates = ranked.stream().limit(limit).toList();
    var load = due == null ? candidates : cache.expiring(candidates, due);
    var unread = load.stream().filter(id -> !known.containsKey(id)).toList();
    for (var from = 0; from < unread.size(); from += BATCH) {
      reads
          .byIds(unread.subList(from, Math.min(unread.size(), from + BATCH)))
          .forEach(item -> known.put(item.getItemId(), item));
    }
    var loaded = 0;
    for (var itemId : load) {
      var item = known.get(itemId);
      if (item != null) {
        cache.prime(itemId, ItemSnapshot.of(item));
        loaded++;
      }
    }
    return loaded;
  }
}
