package com.booking.orchestration.orchestration.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One payment attempt of a booking. The {@code version} is the compare-and-set guard: when two pods
 * drive the same saga, the one that saves second fails and stops.
 */
@Entity
@Table(name = "saga_instances")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SagaInstance {

  public static final String TYPE = "booking_payment";

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private String sagaType;

  @Column(nullable = false, updatable = false)
  private UUID bookingId;

  private UUID paymentId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private SagaStatus status;

  @Column(nullable = false)
  private boolean expiryRequested;

  @Getter(AccessLevel.NONE)
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false)
  private Map<String, Object> payload;

  @Version private Long version;

  @Column(nullable = false)
  private Instant nextActionAt;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  private Instant completedAt;

  @Column(length = 500)
  private String failureReason;

  @Column(nullable = false)
  private int stepAttempts;

  /** A saga that will start with the first step. `payload` is what the steps need to know. */
  public static SagaInstance start(
      UUID id, UUID bookingId, Map<String, Object> payload, Instant now) {
    var saga = new SagaInstance();
    saga.id = id;
    saga.sagaType = TYPE;
    saga.bookingId = bookingId;
    saga.status = SagaStatus.STARTED;
    saga.payload = new HashMap<>(payload);
    saga.createdAt = stored(now);
    saga.updatedAt = saga.createdAt;
    saga.nextActionAt = saga.createdAt;
    return saga;
  }

  public Map<String, Object> getPayload() {
    return Map.copyOf(payload);
  }

  public String text(String field) {
    var value = payload.get(field);
    return value == null ? null : value.toString();
  }

  public long number(String field) {
    return ((Number) payload.get(field)).longValue();
  }

  /** Changes the payload; the token of a payment is dropped once it has been used. */
  public void putPayload(String field, Object value) {
    var copy = new HashMap<>(payload);
    if (value == null) {
      copy.remove(field);
    } else {
      copy.put(field, value);
    }
    payload = copy; // a new map, so that the change is seen as a change
  }

  public void assignPayment(UUID paymentId) {
    this.paymentId = paymentId;
  }

  public void assignPaymentIfKnown(UUID paymentId) {
    if (paymentId != null && this.paymentId == null) {
      this.paymentId = paymentId;
    }
  }

  /** Moves to `target`; the next step is due at once and starts with no attempts. */
  public void moveTo(SagaStatus target, Instant now) {
    status = target;
    stepAttempts = 0;
    failureReason = null;
    nextActionAt = stored(now);
    updatedAt = stored(now);
    if (target.isFinished()) {
      completedAt = stored(now);
    }
  }

  /** The step failed in a way that may pass: try again after `delay`. */
  public void retryAfter(Duration delay, String reason, Instant now) {
    stepAttempts++;
    failureReason = truncate(reason);
    nextActionAt = stored(now.plus(delay));
    updatedAt = stored(now);
  }

  /** A person has to look at this saga. */
  public void needsReview(String reason, Instant now) {
    moveTo(SagaStatus.MANUAL_REVIEW, now);
    failureReason = truncate(reason);
  }

  /** Marks the saga as taken by a pod, so that the sweep does not hand it to another one. */
  public void lease(Duration length, Instant now) {
    nextActionAt = stored(now.plus(length));
    updatedAt = stored(now);
  }

  public void failWith(String reason) {
    failureReason = truncate(reason);
  }

  private static String truncate(String text) {
    return text == null || text.length() <= 500 ? text : text.substring(0, 500);
  }

  private static Instant stored(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }
}
