package com.booking.orchestration.common.cache;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * Tells the other instances, over Redis pub/sub, that an entry changed, so that they drop their
 * in-memory copy and read the new one from Redis. A message is {@code instance|cache|key}; an
 * instance ignores its own.
 */
@Slf4j
public class CacheInvalidation implements MessageListener {

  private final String instanceId = UUID.randomUUID().toString();
  private final StringRedisTemplate redis;
  private final String channel;
  private final TieredCaches caches;

  CacheInvalidation(StringRedisTemplate redis, String channel, TieredCaches caches) {
    this.redis = redis;
    this.channel = channel;
    this.caches = caches;
  }

  public String channel() {
    return channel;
  }

  void publish(String cache, String key) {
    try {
      redis.convertAndSend(channel, instanceId + "|" + cache + "|" + key);
    } catch (RuntimeException e) {
      log.warn(
          "Could not tell other instances that {} changed in {}: {}", key, cache, e.toString());
    }
  }

  @Override
  public void onMessage(Message message, byte[] pattern) {
    // The key may contain the separator, so only the first two are significant
    var parts = new String(message.getBody(), StandardCharsets.UTF_8).split("\\|", 3);
    if (parts.length == 3 && !parts[0].equals(instanceId)) {
      caches.find(parts[1]).ifPresent(cache -> cache.evictLocal(parts[2]));
    }
  }
}
