package com.booking.orchestration.booking.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** One status change, appended in the transaction that made it. */
@Entity
@Table(name = "booking_history")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BookingHistory {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  private UUID bookingId;

  @Enumerated(EnumType.STRING)
  private BookingStatus fromStatus;

  @Enumerated(EnumType.STRING)
  private BookingStatus toStatus;

  @Enumerated(EnumType.STRING)
  private StatusReason reason;

  private long bookingVersion;

  private Instant createdAt;

  /** Records the booking's latest change; flush it first, so that its version is final. */
  public static BookingHistory of(Booking booking, BookingStatus fromStatus) {
    var entry = new BookingHistory();
    entry.bookingId = booking.getId();
    entry.fromStatus = fromStatus;
    entry.toStatus = booking.getStatus();
    entry.reason = booking.getStatusReason();
    entry.bookingVersion = booking.getVersion();
    entry.createdAt = booking.getUpdatedAt();
    return entry;
  }
}
