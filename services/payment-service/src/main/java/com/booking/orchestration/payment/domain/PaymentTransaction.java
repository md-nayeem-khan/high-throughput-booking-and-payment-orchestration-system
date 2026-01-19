package com.booking.orchestration.payment.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One call to the gateway for a payment, recorded before the call and completed after it. The
 * payloads are field-whitelisted: never card data.
 */
@Entity
@Table(name = "payment_transactions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentTransaction {

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID paymentId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false)
  private TransactionType type;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private TransactionStatus status;

  @Column(nullable = false, updatable = false)
  private long amountMinor;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(nullable = false, updatable = false, length = 3)
  private String currency;

  /** What the gateway deduplicates on: the same for every retry of this call. */
  @Column(nullable = false, updatable = false)
  private String gatewayIdemKey;

  @Getter(AccessLevel.NONE)
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(updatable = false)
  private Map<String, Object> requestPayload;

  @Getter(AccessLevel.NONE)
  @JdbcTypeCode(SqlTypes.JSON)
  private Map<String, Object> responsePayload;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  private Instant completedAt;

  public Map<String, Object> getRequestPayload() {
    return requestPayload == null ? null : Map.copyOf(requestPayload);
  }

  public Map<String, Object> getResponsePayload() {
    return responsePayload == null ? null : Map.copyOf(responsePayload);
  }

  public static PaymentTransaction pending(
      Payment payment, TransactionType type, Map<String, Object> request, Instant now) {
    var transaction = new PaymentTransaction();
    transaction.id = UUID.randomUUID();
    transaction.paymentId = payment.getId();
    transaction.type = type;
    transaction.status = TransactionStatus.PENDING;
    transaction.amountMinor = payment.getAmountMinor();
    transaction.currency = payment.getCurrency();
    transaction.gatewayIdemKey = idemKey(payment.getId(), type);
    transaction.requestPayload = Map.copyOf(request);
    transaction.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    return transaction;
  }

  /** Deterministic per payment and operation, so that every retry replays at the gateway. */
  public static String idemKey(UUID paymentId, TransactionType type) {
    return paymentId + ":" + type.name().toLowerCase(java.util.Locale.ROOT);
  }

  public void succeed(Map<String, Object> response, Instant now) {
    finish(TransactionStatus.SUCCESS, response, now);
  }

  public void fail(Map<String, Object> response, Instant now) {
    finish(TransactionStatus.FAILED, response, now);
  }

  private void finish(TransactionStatus target, Map<String, Object> response, Instant now) {
    status = target;
    responsePayload = Map.copyOf(response);
    completedAt = now.truncatedTo(ChronoUnit.MICROS);
  }
}
