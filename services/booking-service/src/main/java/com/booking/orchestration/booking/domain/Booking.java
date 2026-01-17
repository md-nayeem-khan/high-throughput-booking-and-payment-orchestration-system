package com.booking.orchestration.booking.domain;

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

import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * A booking and its state machine. Each transition returns whether it changed anything: repeating
 * one that already happened succeeds without effect. Concurrent writers are caught by the version.
 */
@Entity
@Table(name = "bookings")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Booking {

  public static final int MAX_PAYMENT_ATTEMPTS = 3;

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private String userId;

  @Column(name = "inventory_item_id", nullable = false, updatable = false)
  private String itemId;

  @Column(nullable = false, updatable = false)
  private int quantity;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private BookingStatus status;

  @Enumerated(EnumType.STRING)
  private StatusReason statusReason;

  @Column(nullable = false, updatable = false)
  private long amountMinor;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(nullable = false, updatable = false, length = 3)
  private String currency;

  @Column(nullable = false)
  private short paymentAttempts;

  @Column(nullable = false)
  private boolean paymentInFlight;

  @Column(nullable = false, updatable = false)
  private Instant expiresAt;

  @Version private Long version;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  /** A new hold, waiting for payment until `expiresAt`. */
  public static Booking hold(
      UUID id,
      String userId,
      String itemId,
      int quantity,
      long amountMinor,
      String currency,
      Instant expiresAt,
      Instant now) {
    var booking = new Booking();
    booking.id = id;
    booking.userId = userId;
    booking.itemId = itemId;
    booking.quantity = quantity;
    booking.amountMinor = amountMinor;
    booking.currency = currency;
    booking.status = BookingStatus.PENDING_PAYMENT;
    booking.expiresAt = toStored(expiresAt);
    booking.createdAt = toStored(now);
    booking.updatedAt = booking.createdAt;
    return booking;
  }

  /** Payment succeeded. Expiry is moot by then, so a late confirmation is accepted. */
  public boolean confirm(Instant now) {
    if (status == BookingStatus.CONFIRMED) {
      return false;
    }
    requireStatus(BookingStatus.PENDING_PAYMENT, "confirmed");
    moveTo(BookingStatus.CONFIRMED, null, now);
    return true;
  }

  public boolean complete(Instant now) {
    if (status == BookingStatus.COMPLETED) {
      return false;
    }
    requireStatus(BookingStatus.CONFIRMED, "completed");
    moveTo(BookingStatus.COMPLETED, null, now);
    return true;
  }

  public boolean cancel(Instant now) {
    if (status == BookingStatus.CANCELLED) {
      return false;
    }
    requireStatus(BookingStatus.PENDING_PAYMENT, "cancelled");
    requireNoPaymentInFlight();
    moveTo(BookingStatus.CANCELLED, StatusReason.USER_CANCELLED, now);
    return true;
  }

  /** Ends a hold that ran out of time or payment attempts. */
  public boolean expire(StatusReason reason, Instant now) {
    if (status == BookingStatus.EXPIRED) {
      return false;
    }
    requireStatus(BookingStatus.PENDING_PAYMENT, "expired");
    requireNoPaymentInFlight();
    if (reason == StatusReason.TIMEOUT && now.isBefore(expiresAt)) {
      throw new BookingException(ErrorCode.INVALID_STATE, "The hold has not run out yet.");
    }
    moveTo(BookingStatus.EXPIRED, reason, now);
    return true;
  }

  public PaymentStatus paymentStatus() {
    if (status == BookingStatus.CONFIRMED || status == BookingStatus.COMPLETED) {
      return PaymentStatus.CONFIRMED;
    }
    if (paymentInFlight) {
      return PaymentStatus.PROCESSING;
    }
    return paymentAttempts > 0 ? PaymentStatus.DECLINED : PaymentStatus.NONE;
  }

  public int paymentAttemptsRemaining() {
    return MAX_PAYMENT_ATTEMPTS - paymentAttempts;
  }

  private void requireStatus(BookingStatus required, String action) {
    if (status != required) {
      throw new BookingException(
          ErrorCode.INVALID_STATE, "A " + status + " booking cannot be " + action + ".");
    }
  }

  private void requireNoPaymentInFlight() {
    if (paymentInFlight) {
      throw new BookingException(
          ErrorCode.PAYMENT_IN_PROGRESS, "A payment attempt is in progress; wait for its outcome.");
    }
  }

  private void moveTo(BookingStatus target, StatusReason reason, Instant now) {
    status = target;
    statusReason = reason;
    paymentInFlight = false;
    updatedAt = toStored(now);
  }

  /** The database keeps microseconds; anything finer would not survive a round trip. */
  private static Instant toStored(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }
}
