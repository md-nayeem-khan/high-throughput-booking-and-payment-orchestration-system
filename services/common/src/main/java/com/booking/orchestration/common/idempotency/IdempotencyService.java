package com.booking.orchestration.common.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Remembers, in Redis, which requests have run and what they answered. A request is claimed before
 * it runs and its response stored when it ends, for 24 hours by default. Redis failing never fails
 * a request: {@link State#BYPASS} tells the caller to go on without the claim.
 */
@Slf4j
public class IdempotencyService {

  public enum State {
    /**
     * Nobody has run this request: the caller now holds the claim and must finish or release it.
     */
    NEW,
    /** The same request is running now. */
    IN_PROGRESS,
    /** The same request has finished; {@link Outcome#result()} is its response. */
    COMPLETED,
    /** The key was used for a different request. */
    MISMATCH,
    /** Redis could not be asked. */
    BYPASS
  }

  public record Outcome(State state, StoredResult result) {}

  /** What is stored under a key. */
  record Record(String state, String requestHash, StoredResult result) {}

  /** Claims a key if it is free, and returns what is there if it is not. */
  private static final RedisScript<String> CLAIM =
      new DefaultRedisScript<>(
          """
          local current = redis.call('GET', KEYS[1])
          if current then return current end
          redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
          return nil
          """,
          String.class);

  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final IdempotencyProperties properties;
  private final MeterRegistry meters;

  public IdempotencyService(
      StringRedisTemplate redis,
      ObjectMapper json,
      IdempotencyProperties properties,
      MeterRegistry meters) {
    this.redis = redis;
    this.json = json;
    this.properties = properties;
    this.meters = meters;
  }

  /**
   * Claims the request, or says why it cannot be.
   *
   * @param scope whose key it is, and for which operation
   * @param requestHash everything that makes two requests the same one
   */
  public Outcome begin(String scope, String key, String requestHash) {
    try {
      var started = write(new Record("IN_PROGRESS", requestHash, null));
      var existing =
          redis.execute(
              CLAIM,
              List.of(redisKey(scope, key)),
              started,
              Long.toString(properties.lockTtl().toSeconds()));
      if (existing == null) {
        return count(new Outcome(State.NEW, null));
      }
      var stored = json.readValue(existing, Record.class);
      if (!sameHash(stored.requestHash(), requestHash)) {
        return count(new Outcome(State.MISMATCH, null));
      }
      return count(
          "COMPLETED".equals(stored.state())
              ? new Outcome(State.COMPLETED, stored.result())
              : new Outcome(State.IN_PROGRESS, null));
    } catch (RuntimeException | JsonProcessingException e) {
      log.warn("Idempotency check skipped, Redis unavailable: {}", e.toString());
      return count(new Outcome(State.BYPASS, null));
    }
  }

  /** Stores the response of a request this caller claimed. */
  public void complete(String scope, String key, String requestHash, StoredResult result) {
    try {
      redis
          .opsForValue()
          .set(
              redisKey(scope, key),
              write(new Record("COMPLETED", requestHash, result)),
              properties.ttl());
    } catch (RuntimeException e) {
      log.warn("Could not store the response for replay: {}", e.toString());
    }
  }

  /** Gives the claim up after a failure, so that a repeat may run. */
  public void release(String scope, String key) {
    try {
      redis.delete(redisKey(scope, key));
    } catch (RuntimeException e) {
      log.warn("Could not release an idempotency claim, it expires on its own: {}", e.toString());
    }
  }

  private static boolean sameHash(String stored, String given) {
    return MessageDigest.isEqual(
        stored.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
  }

  private Outcome count(Outcome outcome) {
    meters.counter("platform.idempotency.requests", "state", outcome.state().name()).increment();
    return outcome;
  }

  private String write(Record record) {
    try {
      return json.writeValueAsString(record);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Hashed, so that a long or odd key cannot make a long or odd Redis key. */
  private String redisKey(String scope, String key) {
    return properties.keyPrefix() + ":" + sha256(scope + "\n" + key);
  }

  public static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
