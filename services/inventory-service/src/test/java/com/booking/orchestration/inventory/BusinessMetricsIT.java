package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.booking.orchestration.inventory.error.InventoryException;
import com.booking.orchestration.inventory.service.InventoryService;

import io.micrometer.core.instrument.MeterRegistry;

/** The numbers that show how contended the items are. */
class BusinessMetricsIT extends IntegrationTestBase {

  @Autowired InventoryService service;
  @Autowired MeterRegistry meters;

  private double count(String name, String tag, String value) {
    var counter = meters.find(name).tag(tag, value).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void countsReservationsByOutcomeAndTimesThem() {
    createItem(1);
    var reserved = count("inventory.reservations", "outcome", "reserved");
    var soldOut = count("inventory.reservations", "outcome", "sold_out");
    var contention = count("inventory.contention", "kind", "sold_out");

    service.reserve(UUID.randomUUID(), item, 1);
    assertThatThrownBy(() -> service.reserve(UUID.randomUUID(), item, 1))
        .isInstanceOf(InventoryException.class);

    assertThat(count("inventory.reservations", "outcome", "reserved")).isEqualTo(reserved + 1);
    assertThat(count("inventory.reservations", "outcome", "sold_out")).isEqualTo(soldOut + 1);
    assertThat(count("inventory.contention", "kind", "sold_out")).isEqualTo(contention + 1);
    assertThat(meters.get("inventory.reserve").tag("outcome", "sold_out").timer().count())
        .isGreaterThanOrEqualTo(1);
  }
}
