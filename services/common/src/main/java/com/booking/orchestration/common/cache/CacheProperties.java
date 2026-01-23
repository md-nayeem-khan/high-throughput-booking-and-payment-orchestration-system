package com.booking.orchestration.common.cache;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the two-level cache. The defaults are the design's: a minute in memory, five minutes
 * in Redis, and the top 1000 items warmed at start.
 *
 * @param l1Ttl how long an entry lives in the memory of one instance
 * @param l2Ttl how long an entry lives in Redis, shared by all instances
 * @param staleTtl how long the last known value is kept for use while its source is down
 * @param warmCount how many entries a warm-up loads per cache
 */
@ConfigurationProperties("platform.cache")
public record CacheProperties(
    Duration l1Ttl,
    long l1MaxSize,
    Duration l2Ttl,
    Duration staleTtl,
    int warmCount,
    String invalidationChannel,
    String keyPrefix) {

  public CacheProperties {
    l1Ttl = l1Ttl == null ? Duration.ofMinutes(1) : l1Ttl;
    l1MaxSize = l1MaxSize <= 0 ? 10_000 : l1MaxSize;
    l2Ttl = l2Ttl == null ? Duration.ofMinutes(5) : l2Ttl;
    staleTtl = staleTtl == null ? Duration.ofHours(1) : staleTtl;
    warmCount = warmCount <= 0 ? 1000 : warmCount;
    invalidationChannel =
        invalidationChannel == null ? "platform:cache:invalidate" : invalidationChannel;
    keyPrefix = keyPrefix == null ? "cache" : keyPrefix;
  }

  public static CacheProperties defaults() {
    return new CacheProperties(null, 0, null, null, 0, null, null);
  }
}
