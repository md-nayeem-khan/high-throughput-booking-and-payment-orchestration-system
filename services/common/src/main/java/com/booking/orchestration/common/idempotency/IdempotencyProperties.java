package com.booking.orchestration.common.idempotency;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param ttl how long a finished response is kept for replay
 * @param lockTtl how long a started request blocks its repeats, if it never finishes
 */
@ConfigurationProperties("platform.idempotency")
public record IdempotencyProperties(Duration ttl, Duration lockTtl, String keyPrefix) {

  public IdempotencyProperties {
    ttl = ttl == null ? Duration.ofHours(24) : ttl;
    lockTtl = lockTtl == null ? Duration.ofSeconds(60) : lockTtl;
    keyPrefix = keyPrefix == null ? "idem" : keyPrefix;
  }
}
