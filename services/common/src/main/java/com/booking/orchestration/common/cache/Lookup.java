package com.booking.orchestration.common.cache;

/**
 * The result of a read through the cache.
 *
 * @param stale true when the source failed and this is the last known value
 */
public record Lookup<V>(V value, boolean stale) {}
