package com.booking.orchestration.inventory.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.common.cache.Lookup;
import com.booking.orchestration.common.resilience.DatabaseRetry;
import com.booking.orchestration.inventory.config.InventoryProperties;
import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.domain.InventoryRepository;
import com.booking.orchestration.inventory.domain.InventoryReservation;
import com.booking.orchestration.inventory.domain.InventoryReservationRepository;
import com.booking.orchestration.inventory.domain.ReservationStatus;
import com.booking.orchestration.inventory.error.ErrorCode;
import com.booking.orchestration.inventory.error.InventoryException;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;

/**
 * Reserves, confirms and releases units, and changes capacities. Reserve, confirm and release may
 * be repeated: each first attempts its transition, and then reads the reservation where needed to
 * tell a repetition from a failure. They run outside a transaction on purpose, so that the item's
 * row is unlocked again before that read.
 */
@Service
@RequiredArgsConstructor
public class InventoryService {

  /** What a booking holds: the price per unit and the deadline to pay by. */
  public record Hold(long unitPriceMinor, String currency, Instant expiresAt) {}

  private final InventoryRepository items;
  private final InventoryReservationRepository reservations;
  private final InventoryProperties properties;
  private final TransactionTemplate transactions;
  private final RetryTemplate conflictRetry;
  private final Clock clock;
  private final AvailabilityCache availability;
  private final MeterRegistry meters;
  private final InventoryEvents events;

  public Inventory get(String itemId) {
    return items
        .findById(itemId)
        .orElseThrow(() -> new InventoryException(ErrorCode.NOT_FOUND, "There is no such item."));
  }

  /** What to show of an item: cached, and the last known state if the database is down. */
  public Lookup<ItemSnapshot> availability(String itemId) {
    return availability.lookup(itemId, () -> get(itemId));
  }

  /** Holds units for a booking. Repeating it returns the existing hold. */
  @DatabaseRetry
  public Hold reserve(UUID bookingId, String itemId, int quantity) {
    var timer = Timer.start(meters);
    var outcome = "reserved";
    try {
      return hold(bookingId, itemId, quantity);
    } catch (InventoryException e) {
      outcome = e.getCode() == ErrorCode.SOLD_OUT ? "sold_out" : "rejected";
      if (e.getCode() == ErrorCode.SOLD_OUT) {
        // Demand beyond supply: how contended the items are
        meters.counter("inventory.contention", "kind", "sold_out").increment();
      }
      throw e;
    } finally {
      meters.counter("inventory.reservations", "outcome", outcome).increment();
      timer.stop(meters.timer("inventory.reserve", "outcome", outcome));
    }
  }

  private Hold hold(UUID bookingId, String itemId, int quantity) {
    try {
      var expiresAt = clock.instant().plus(properties.holdTtl());
      // The hold and its event commit together; the transaction ends before the item is read again
      transactions.executeWithoutResult(
          tx -> {
            if (reservations.reserve(bookingId, itemId, quantity, expiresAt) == 1) {
              events.reserved(bookingId, itemId, quantity, expiresAt);
            }
          });
    } catch (DataIntegrityViolationException e) {
      // Expected only when a simultaneous call reserved for this booking
      meters.counter("inventory.contention", "kind", "duplicate_request").increment();
      if (reservations.findByBookingId(bookingId).isEmpty()) {
        throw e;
      }
    }
    var item = get(itemId);
    availability.refresh(item);
    var reservation =
        reservations
            .findByBookingId(bookingId)
            .orElseThrow(
                () ->
                    new InventoryException(
                        ErrorCode.SOLD_OUT,
                        "Requested " + quantity + " units; " + item.available() + " available."));
    if (!reservation.getItemId().equals(itemId) || reservation.getQuantity() != quantity) {
      throw new InventoryException(
          ErrorCode.INVALID_STATE, "The booking already has a different reservation.");
    }
    if (reservation.getStatus() == ReservationStatus.RELEASED
        || reservation.getStatus() == ReservationStatus.EXPIRED) {
      throw invalidState(reservation, "reserved again");
    }
    return new Hold(item.getPriceMinor(), item.getCurrency(), reservation.getExpiresAt());
  }

  /**
   * Sells the units a booking holds. Also accepted after the deadline, as long as nothing released
   * the hold. Repeating it has no effect.
   */
  @DatabaseRetry
  public void confirm(UUID bookingId, String itemId) {
    if (reservations.confirm(bookingId, itemId) == 1) {
      availability.refresh(itemId);
      return;
    }
    var reservation =
        reservations
            .findByBookingId(bookingId)
            .filter(r -> r.getItemId().equals(itemId))
            .orElseThrow(
                () ->
                    new InventoryException(
                        ErrorCode.NOT_FOUND, "The booking has no reservation of this item."));
    if (reservation.getStatus() != ReservationStatus.CONFIRMED) {
      throw invalidState(reservation, "confirmed");
    }
  }

  /** Frees the units a booking holds, if any. Units already sold are not freed. */
  @DatabaseRetry
  public void release(UUID bookingId, String itemId, ReleaseReason reason) {
    var released =
        transactions.execute(
            tx -> {
              var held = reservations.findByBookingId(bookingId).map(r -> r.getQuantity());
              var done = reservations.release(bookingId, itemId, reason.getOutcome().name());
              if (done == 1) {
                events.released(bookingId, itemId, held.orElse(0), reason);
              }
              return done == 1;
            });
    if (Boolean.TRUE.equals(released)) {
      availability.refresh(itemId);
      return;
    }
    reservations
        .findByBookingId(bookingId)
        .filter(r -> r.getItemId().equals(itemId) && r.getStatus() == ReservationStatus.CONFIRMED)
        .ifPresent(
            r -> {
              throw invalidState(r, "released");
            });
  }

  /**
   * Sets an item's capacity. Every reservation advances the item's version, so on a busy item this
   * may need several attempts.
   *
   * @throws org.springframework.dao.OptimisticLockingFailureException if every attempt lost
   */
  public Inventory changeCapacity(String itemId, int capacity) {
    var changed =
        conflictRetry.execute(
            attempt ->
                transactions.execute(
                    tx -> {
                      var item = get(itemId);
                      item.changeCapacity(capacity, clock.instant());
                      return items.saveAndFlush(item);
                    }));
    availability.refresh(changed);
    return changed;
  }

  private static InventoryException invalidState(InventoryReservation reservation, String action) {
    return new InventoryException(
        ErrorCode.INVALID_STATE,
        "A " + reservation.getStatus() + " reservation cannot be " + action + ".");
  }
}
