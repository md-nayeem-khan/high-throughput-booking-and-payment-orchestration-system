package com.booking.orchestration.booking.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.error.Problems;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/** Runs a request at most once per user and Idempotency-Key. */
@Component
@RequiredArgsConstructor
public class IdempotentExecutor {

  private static final int MAX_KEY_LENGTH = 100;

  /** Failures that a repeat cannot change, so they are stored like successes. */
  private static final Set<ErrorCode> FINAL_ERRORS =
      Set.of(
          ErrorCode.VALIDATION_FAILED,
          ErrorCode.NOT_FOUND,
          ErrorCode.SOLD_OUT,
          ErrorCode.INVALID_STATE,
          ErrorCode.HOLD_LIMIT_EXCEEDED);

  private final IdempotencyStore store;
  private final ObjectMapper json;

  /**
   * Replays the stored response, or runs `operation` with the key's resource id. The operation
   * stores its own successful response, in the transaction that makes its change.
   *
   * @param canonicalRequest everything that makes two requests the same one
   * @param resourceId the id to assign if the key is new
   */
  public StoredResponse execute(
      HttpServletRequest request,
      String userId,
      String key,
      String canonicalRequest,
      UUID resourceId,
      Function<UUID, StoredResponse> operation) {
    requireUsable(key);
    var hash = sha256(canonicalRequest);
    var id = resourceId;
    if (!store.insert(userId, key, hash, resourceId)) {
      var entry = store.find(userId, key).orElseThrow(IdempotentExecutor::inProgress);
      if (!matches(entry.requestHash(), hash)) {
        throw new BookingException(
            ErrorCode.IDEMPOTENCY_KEY_MISMATCH,
            "This Idempotency-Key was used for a different request.");
      }
      if (entry.completed()) {
        return new StoredResponse(entry.responseStatus(), entry.responseBody(), true);
      }
      if (!store.takeOver(userId, key)) {
        throw inProgress();
      }
      id = entry.resourceId();
    }
    return run(request, userId, key, id, operation);
  }

  private StoredResponse run(
      HttpServletRequest request,
      String userId,
      String key,
      UUID resourceId,
      Function<UUID, StoredResponse> operation) {
    var finished = false;
    try {
      var response = operation.apply(resourceId);
      finished = true;
      return response;
    } catch (BookingException e) {
      if (FINAL_ERRORS.contains(e.getCode())) {
        var status = e.getCode().getStatus().value();
        store.complete(userId, key, status, toJson(Problems.of(e, request)));
        finished = true;
      }
      throw e;
    } finally {
      if (!finished) {
        store.releaseLease(userId, key);
      }
    }
  }

  private String toJson(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void requireUsable(String key) {
    if (!StringUtils.hasText(key)) {
      throw new BookingException(
          ErrorCode.IDEMPOTENCY_KEY_REQUIRED,
          "Send an Idempotency-Key header with every mutating request.");
    }
    if (key.length() > MAX_KEY_LENGTH) {
      throw new BookingException(
          ErrorCode.VALIDATION_FAILED, "Idempotency-Key is longer than 100 characters.");
    }
  }

  private static BookingException inProgress() {
    return new BookingException(
        ErrorCode.REQUEST_IN_PROGRESS, "A request with this Idempotency-Key is still running.");
  }

  private static boolean matches(String stored, String given) {
    return MessageDigest.isEqual(
        stored.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
  }

  private static String sha256(String text) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
