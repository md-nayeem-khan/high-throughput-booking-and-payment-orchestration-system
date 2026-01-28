package com.booking.orchestration.inventory.service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.events.EventOutbox;
import com.booking.orchestration.common.events.EventTopics;
import com.booking.orchestration.events.InventoryReleased;
import com.booking.orchestration.events.InventoryReserved;

import lombok.RequiredArgsConstructor;

/**
 * The inventory's events. They go to the outbox, so call these inside the transaction that changes
 * the reservation. Events are keyed by item, which keeps the history of one item in order.
 */
@Component
@RequiredArgsConstructor
class InventoryEvents {

  private static final String AGGREGATE = "inventory";

  private final EventOutbox outbox;
  private final Clock clock;

  void reserved(UUID bookingId, String itemId, int quantity, Instant expiresAt) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.INVENTORY,
        AGGREGATE,
        itemId,
        InventoryReserved.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setBookingId(bookingId.toString())
            .setItemId(itemId)
            .setQuantity(quantity)
            .setExpiresAt(expiresAt)
            .build());
  }

  /** The units held by the booking were freed; `reason` says why. */
  void released(UUID bookingId, String itemId, int quantity, ReleaseReason reason) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.INVENTORY,
        AGGREGATE,
        itemId,
        InventoryReleased.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setBookingId(bookingId.toString())
            .setItemId(itemId)
            .setQuantity(quantity)
            .setReason(reason.getOutcome() + ":" + reason.name())
            .build());
  }
}
