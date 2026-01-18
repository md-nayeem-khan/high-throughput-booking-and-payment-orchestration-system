package com.booking.orchestration.inventory.domain;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * The reservation state machine (ADR-004). Each transition is one statement that changes the
 * reservation and the item's counters together, and only if its precondition holds. It returns 1,
 * or 0 if it changed nothing. Run on its own, a transition keeps the item's row locked only for its
 * own duration, so many bookings of one item can take turns quickly.
 */
public interface InventoryReservationRepository extends Repository<InventoryReservation, UUID> {

  Optional<InventoryReservation> findByBookingId(UUID bookingId);

  /**
   * Holds units if enough are free and the booking has no reservation yet.
   *
   * @throws org.springframework.dao.DataIntegrityViolationException if a simultaneous call reserved
   *     for the same booking
   */
  @Transactional
  @Modifying
  @Query(
      nativeQuery = true,
      value =
          """
          WITH item AS (
            UPDATE inventory
            SET reserved = reserved + :quantity, version = version + 1, updated_at = now()
            WHERE item_id = :itemId
              AND total_capacity - reserved - sold >= :quantity
              AND NOT EXISTS (
                SELECT 1 FROM inventory_reservations WHERE booking_id = :bookingId)
            RETURNING item_id
          )
          INSERT INTO inventory_reservations (item_id, booking_id, quantity, status, expires_at)
          SELECT item_id, :bookingId, :quantity, 'RESERVED', :expiresAt FROM item
          """)
  int reserve(
      @Param("bookingId") UUID bookingId,
      @Param("itemId") String itemId,
      @Param("quantity") int quantity,
      @Param("expiresAt") Instant expiresAt);

  /** Turns held units into sold ones. */
  @Transactional
  @Modifying
  @Query(
      nativeQuery = true,
      value =
          """
          WITH hold AS (
            UPDATE inventory_reservations
            SET status = 'CONFIRMED', updated_at = now()
            WHERE booking_id = :bookingId AND item_id = :itemId AND status = 'RESERVED'
            RETURNING item_id, quantity
          )
          UPDATE inventory i
          SET reserved = i.reserved - hold.quantity, sold = i.sold + hold.quantity,
            version = i.version + 1, updated_at = now()
          FROM hold
          WHERE i.item_id = hold.item_id
          """)
  int confirm(@Param("bookingId") UUID bookingId, @Param("itemId") String itemId);

  /**
   * Frees held units.
   *
   * @param target RELEASED or EXPIRED
   */
  @Transactional
  @Modifying
  @Query(
      nativeQuery = true,
      value =
          """
          WITH hold AS (
            UPDATE inventory_reservations
            SET status = :target, updated_at = now()
            WHERE booking_id = :bookingId AND item_id = :itemId AND status = 'RESERVED'
            RETURNING item_id, quantity
          )
          UPDATE inventory i
          SET reserved = i.reserved - hold.quantity, version = i.version + 1, updated_at = now()
          FROM hold
          WHERE i.item_id = hold.item_id
          """)
  int release(
      @Param("bookingId") UUID bookingId,
      @Param("itemId") String itemId,
      @Param("target") String target);
}
