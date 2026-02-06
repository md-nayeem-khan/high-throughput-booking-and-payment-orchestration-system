package com.booking.orchestration.payment.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

import com.booking.orchestration.payment.error.ErrorCode;
import com.booking.orchestration.payment.error.PaymentException;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One payment attempt and its state machine. A transition returns whether it changed anything:
 * repeating one that already happened succeeds without effect. Concurrent writers are caught by the
 * version.
 */
@Entity
@Table(name = "payments")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment {

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID bookingId;

  @Column(nullable = false, updatable = false)
  private String userId;

  @Column(nullable = false, updatable = false)
  private long amountMinor;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(nullable = false, updatable = false, length = 3)
  private String currency;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private PaymentStatus status;

  private String gatewayRef;

  /** Brand and last four digits of the card, for display; never more of it */
  private String cardBrand;

  @Column(name = "card_last4", length = 4)
  private String cardLast4;

  @Version private Long version;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  /** A new attempt, about to ask the gateway for an authorization. */
  public static Payment authorizing(
      UUID id, UUID bookingId, String userId, long amountMinor, String currency, Instant now) {
    var payment = new Payment();
    payment.id = id;
    payment.bookingId = bookingId;
    payment.userId = userId;
    payment.amountMinor = amountMinor;
    payment.currency = currency;
    payment.status = PaymentStatus.AUTHORIZING;
    payment.createdAt = toStored(now);
    payment.updatedAt = payment.createdAt;
    return payment;
  }

  /** The gateway's answer is awaited, also after an ambiguous one. */
  public boolean retryAuthorization(Instant now) {
    if (status == PaymentStatus.AUTHORIZING) {
      return false;
    }
    requireStatus(PaymentStatus.AUTH_UNKNOWN, "authorized");
    moveTo(PaymentStatus.AUTHORIZING, now);
    return true;
  }

  public boolean authorized(String reference, Instant now) {
    return authorized(reference, null, now);
  }

  /** As {@link #authorized(String, Instant)}, keeping what may be shown of the card, if known. */
  public boolean authorized(String reference, CardDisplay card, Instant now) {
    if (status == PaymentStatus.AUTHORIZED) {
      return false;
    }
    requireStatus(PaymentStatus.AUTHORIZING, "authorized");
    gatewayRef = reference;
    if (card != null) {
      cardBrand = card.brand();
      cardLast4 = card.last4();
    }
    moveTo(PaymentStatus.AUTHORIZED, now);
    return true;
  }

  public boolean declined(Instant now) {
    if (status == PaymentStatus.DECLINED) {
      return false;
    }
    requireStatus(PaymentStatus.AUTHORIZING, "declined");
    moveTo(PaymentStatus.DECLINED, now);
    return true;
  }

  public boolean authorizationUnknown(Instant now) {
    if (status == PaymentStatus.AUTH_UNKNOWN) {
      return false;
    }
    requireStatus(PaymentStatus.AUTHORIZING, "left undecided");
    moveTo(PaymentStatus.AUTH_UNKNOWN, now);
    return true;
  }

  /** Starts a capture; also true while an earlier one is still undecided. */
  public boolean beginCapture(Instant now) {
    if (status == PaymentStatus.CAPTURING) {
      return false;
    }
    requireStatus(PaymentStatus.AUTHORIZED, "captured");
    moveTo(PaymentStatus.CAPTURING, now);
    return true;
  }

  public boolean captured(Instant now) {
    if (status == PaymentStatus.CAPTURED) {
      return false;
    }
    requireStatus(PaymentStatus.CAPTURING, "captured");
    moveTo(PaymentStatus.CAPTURED, now);
    return true;
  }

  /** The gateway refused to capture the authorization. */
  public boolean failed(Instant now) {
    if (status == PaymentStatus.FAILED) {
      return false;
    }
    requireStatus(PaymentStatus.CAPTURING, "failed");
    moveTo(PaymentStatus.FAILED, now);
    return true;
  }

  public boolean voided(Instant now) {
    if (status == PaymentStatus.VOIDED) {
      return false;
    }
    requireStatus(PaymentStatus.AUTHORIZED, "voided");
    moveTo(PaymentStatus.VOIDED, now);
    return true;
  }

  /** Money of a capture was given back. */
  public boolean refunded(Instant now) {
    if (status == PaymentStatus.REFUNDED) {
      return false;
    }
    requireStatus(PaymentStatus.CAPTURED, "refunded");
    moveTo(PaymentStatus.REFUNDED, now);
    return true;
  }

  private void requireStatus(PaymentStatus required, String action) {
    if (status != required) {
      throw new PaymentException(
          ErrorCode.INVALID_STATE, "A " + status + " payment cannot be " + action + ".");
    }
  }

  private void moveTo(PaymentStatus target, Instant now) {
    status = target;
    updatedAt = toStored(now);
  }

  /** The database keeps microseconds; anything finer would not survive a round trip. */
  private static Instant toStored(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }
}
