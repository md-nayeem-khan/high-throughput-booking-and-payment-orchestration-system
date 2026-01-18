package com.booking.orchestration.inventory.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.Immutable;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * The units held for one booking. Only for reading: the statements of {@link
 * InventoryReservationRepository} create and change reservations.
 */
@Entity
@Immutable
@Table(name = "inventory_reservations")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class InventoryReservation {

  @Id private UUID id;

  private String itemId;

  private UUID bookingId;

  private int quantity;

  @Enumerated(EnumType.STRING)
  private ReservationStatus status;

  private Instant expiresAt;

  private Instant createdAt;

  private Instant updatedAt;
}
