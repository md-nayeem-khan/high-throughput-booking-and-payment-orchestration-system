package com.booking.orchestration.common.cache;

import java.util.List;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/** Runs the warmers once the application is ready, off the start-up path, and never fails it. */
@Slf4j
public class CacheWarmup {

  private final List<CacheWarmer> warmers;
  private final int limit;
  private final MeterRegistry meters;

  public CacheWarmup(List<CacheWarmer> warmers, int limit, MeterRegistry meters) {
    this.warmers = warmers;
    this.limit = limit;
    this.meters = meters;
  }

  @EventListener(ApplicationReadyEvent.class)
  void onReady() {
    if (warmers.isEmpty()) {
      return;
    }
    var thread = new Thread(this::runAll, "cache-warmup");
    thread.setDaemon(true);
    thread.start();
  }

  /** Warms every cache, one after the other; a failing warmer is logged and skipped. */
  void runAll() {
    for (var warmer : warmers) {
      try {
        var loaded = warmer.warm(limit);
        meters.counter("platform.cache.warmed", "cache", warmer.cache()).increment(loaded);
        log.info("Warmed {} entries of cache {}", loaded, warmer.cache());
      } catch (RuntimeException e) {
        log.warn("Could not warm cache {}: {}", warmer.cache(), e.toString());
      }
    }
  }
}
