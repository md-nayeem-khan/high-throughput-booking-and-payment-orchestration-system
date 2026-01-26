package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

import com.booking.orchestration.booking.service.BookingService;
import com.booking.orchestration.booking.service.QueuedBookingSweep;
import com.booking.orchestration.common.resilience.PlatformResilience;
import com.github.tomakehurst.wiremock.client.WireMock;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/** What the service does while inventory is down: queue the booking, and show what it can. */
@TestPropertySource(properties = {"booking.queue.enabled=true", "booking.queue.max-wait=15m"})
class QueuedBookingIT extends IntegrationTestBase {

  @Autowired BookingService service;
  @Autowired QueuedBookingSweep sweep;
  @Autowired CircuitBreakerRegistry breakers;
  @Autowired MeterRegistry meters;

  /** Failures of one test must not leave the circuit open for the next. */
  @BeforeEach
  void closeTheCircuit() {
    breakers.circuitBreaker(PlatformResilience.INVENTORY).reset();
  }

  private static void inventoryDown() {
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(500)));
  }

  private String statusOf(UUID id) {
    return jdbc.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, id);
  }

  @Test
  void acceptsABookingWhileInventoryIsDownThenHoldsItWhenItReturns() throws Exception {
    inventoryDown();
    var result =
        create("q-1", "item-q1", 2)
            .andExpect(status().isAccepted())
            .andExpect(header().exists(HttpHeaders.LOCATION))
            .andExpect(jsonPath("$.status").value("QUEUED"))
            .andExpect(jsonPath("$.amount").doesNotExist());
    var id = UUID.fromString(body(result).path("bookingId").asText());
    assertThat(statusOf(id)).isEqualTo("QUEUED");

    sweep.run(); // still down: stays queued
    assertThat(statusOf(id)).isEqualTo("QUEUED");

    stubReserve(Instant.now().plusSeconds(600));
    sweep.run();

    fetch(id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
        .andExpect(jsonPath("$.amount.amountMinor").value(500))
        .andExpect(jsonPath("$.links.payment").exists());
  }

  @Test
  void repeatingTheRequestReplaysTheAcceptance() throws Exception {
    inventoryDown();
    var first = body(create("q-2", "item-q2", 1).andExpect(status().isAccepted()));
    create("q-2", "item-q2", 1)
        .andExpect(status().isAccepted())
        .andExpect(header().string("Idempotent-Replay", "true"))
        .andExpect(jsonPath("$.bookingId").value(first.path("bookingId").asText()));
  }

  @Test
  void aQueuedBookingCountsAgainstTheHoldLimit() throws Exception {
    inventoryDown();
    create("q-3a", "item-q3", 1).andExpect(status().isAccepted());
    create("q-3b", "item-q3", 1).andExpect(status().isConflict());
  }

  @Test
  void canBeCancelledWhileQueued() throws Exception {
    inventoryDown();
    var id = UUID.fromString(body(create("q-4", "item-q4", 1)).path("bookingId").asText());
    cancel("q-4-cancel", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertThat(service.promote(id)).isFalse();
  }

  @Test
  void givesUpWhenTheItemSoldOutInTheMeantime() throws Exception {
    inventoryDown();
    var id = UUID.fromString(body(create("q-5", "item-q5", 1)).path("bookingId").asText());
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(409)));

    sweep.run();

    fetch(id)
        .andExpect(jsonPath("$.status").value("EXPIRED"))
        .andExpect(jsonPath("$.statusReason").value("SOLD_OUT"));
  }

  @Test
  void givesUpOnABookingThatWaitedTooLong() throws Exception {
    inventoryDown();
    var id = UUID.fromString(body(create("q-6", "item-q6", 1)).path("bookingId").asText());
    jdbc.update("UPDATE bookings SET created_at = now() - interval '1 hour' WHERE id = ?", id);

    sweep.run();

    fetch(id)
        .andExpect(jsonPath("$.status").value("EXPIRED"))
        .andExpect(jsonPath("$.statusReason").value("QUEUE_TIMEOUT"));
  }

  @Test
  void showsTheItemOnRequest() throws Exception {
    var id = book("item-i1");
    INVENTORY.stubFor(
        WireMock.get(urlPathMatching(".*/api/v1/inventory/item-i1"))
            .willReturn(okJson("{\"itemId\":\"item-i1\",\"available\":7}")));

    perform(get("/api/v1/bookings/{id}?include=item", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.item.available").value(7))
        .andExpect(jsonPath("$.item.stale").value(false))
        .andExpect(jsonPath("$.missing").doesNotExist());
  }

  @Test
  void answersPartiallyWhenInventoryCannotShowTheItem() throws Exception {
    var id = book("item-i2");
    INVENTORY.stubFor(
        WireMock.get(urlPathMatching(".*/api/v1/inventory/item-i2"))
            .willReturn(aResponse().withStatus(500)));

    perform(get("/api/v1/bookings/{id}?include=item", id))
        .andExpect(status().isPartialContent())
        .andExpect(jsonPath("$.bookingId").value(id.toString()))
        .andExpect(jsonPath("$.missing[0]").value("item"))
        .andExpect(jsonPath("$.item").doesNotExist());
  }

  private double count(String name, String tag, String value) {
    var counter = meters.find(name).tag(tag, value).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void countsWhatBecomesOfEachRequestAndTheQueue() throws Exception {
    var queued = count("booking.requests", "outcome", "queued");
    var created = count("booking.requests", "outcome", "created");
    var promoted = count("booking.queue.promoted", "result", "promoted");
    var statusQueued = count("booking.status.changes", "to", "QUEUED");

    inventoryDown();
    create("m-1", "item-m1", 1).andExpect(status().isAccepted());
    sweep.run();
    assertThat(meters.get("booking.queue.depth").gauge().value()).isGreaterThanOrEqualTo(1);

    stubReserve(Instant.now().plusSeconds(600));
    sweep.run();
    book("item-m2");

    assertThat(count("booking.requests", "outcome", "queued")).isEqualTo(queued + 1);
    assertThat(count("booking.requests", "outcome", "created")).isEqualTo(created + 1);
    assertThat(count("booking.queue.promoted", "result", "promoted"))
        .isGreaterThanOrEqualTo(promoted + 1);
    assertThat(count("booking.status.changes", "to", "QUEUED")).isEqualTo(statusQueued + 1);
  }

  @Test
  void countsARefusalByItsReason() throws Exception {
    var before = count("booking.requests", "outcome", "sold_out");
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(409)));

    create("m-2", "item-m3", 1).andExpect(status().isConflict());

    assertThat(count("booking.requests", "outcome", "sold_out")).isEqualTo(before + 1);
  }
}
