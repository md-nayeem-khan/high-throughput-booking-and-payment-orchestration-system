package com.booking.orchestration.common.cache;

/** Loads the most used entries of one cache, so that the first requests after a start hit. */
public interface CacheWarmer {

  /** The name of the cache, for the log. */
  String cache();

  /**
   * Puts up to {@code limit} of the most used entries into the cache.
   *
   * @return how many were loaded
   */
  int warm(int limit);
}
