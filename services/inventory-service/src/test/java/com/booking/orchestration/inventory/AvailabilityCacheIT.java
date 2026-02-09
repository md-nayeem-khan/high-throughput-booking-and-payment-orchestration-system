package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.booking.orchestration.inventory.domain.InventoryRepository;
import com.booking.orchestration.inventory.service.AvailabilityCache;
import com.booking.orchestration.inventory.service.ItemPopularity;

import io.micrometer.core.instrument.MeterRegistry;

/** The availability cache, in memory only; the Redis levels are tried in the common module. */
@TestPropertySource(properties = "platform.cache.l1-ttl=1500ms")
class AvailabilityCacheIT extends IntegrationTestBase {

  @Autowired MockMvc http;
  @Autowired AvailabilityCache availability;
  @Autowired ItemPopularity popularity;
  @Autowired MeterRegistry meters;
  @SpyBean InventoryRepository items;

  @AfterEach
  void restoreDatabase() {
    org.mockito.Mockito.reset(items);
  }

  private ResultActions fetch(String itemId) throws Exception {
    return http.perform(
        get("/api/v1/inventory/{id}", itemId)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor("alice")));
  }

  private void call(String path, String body) throws Exception {
    http.perform(post(path, item).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().is2xxSuccessful());
  }

  @Test
  void aChangeIsVisibleAtOnceBecauseItWritesThrough() throws Exception {
    createItem(10);
    fetch(item).andExpect(jsonPath("$.available").value(10));
    var booking = UUID.randomUUID();

    call("/api/v1/inventory/{id}/reserve", "{\"bookingId\":\"" + booking + "\",\"quantity\":4}");
    fetch(item).andExpect(jsonPath("$.available").value(6));
    call("/api/v1/inventory/{id}/confirm", "{\"bookingId\":\"" + booking + "\"}");
    fetch(item).andExpect(jsonPath("$.available").value(6));
    call(
        "/api/v1/inventory/{id}/release",
        "{\"bookingId\":\"" + UUID.randomUUID() + "\",\"reason\":\"USER_CANCELLED\"}");
    fetch(item).andExpect(jsonPath("$.available").value(6));
  }

  @Test
  void aReleaseGivesTheUnitsBackToTheCachedAvailability() throws Exception {
    createItem(10);
    var booking = UUID.randomUUID();
    call("/api/v1/inventory/{id}/reserve", "{\"bookingId\":\"" + booking + "\",\"quantity\":4}");
    fetch(item).andExpect(jsonPath("$.available").value(6));

    call(
        "/api/v1/inventory/{id}/release",
        "{\"bookingId\":\"" + booking + "\",\"reason\":\"USER_CANCELLED\"}");

    fetch(item).andExpect(jsonPath("$.available").value(10));
  }

  @Test
  void aCapacityChangeIsWrittenThrough() throws Exception {
    createItem(10);
    fetch(item).andExpect(jsonPath("$.available").value(10));

    http.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                    "/api/v1/admin/inventory/{itemId}/capacity", item)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor("root", "ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"totalCapacity\":25}"))
        .andExpect(status().isOk());

    fetch(item).andExpect(jsonPath("$.available").value(25));
  }

  @Test
  void readsRepeatedlyFromTheCacheNotTheDatabase() throws Exception {
    createItem(10);
    fetch(item).andExpect(status().isOk());
    // A change the cache is not told about shows only once the entry has expired
    jdbc.update("UPDATE inventory SET total_capacity = 99 WHERE item_id = ?", item);

    fetch(item).andExpect(jsonPath("$.available").value(10));
    Thread.sleep(1700);
    fetch(item).andExpect(jsonPath("$.available").value(99));
  }

  @Test
  void aMissingItemIsNotFoundAndNotCached() throws Exception {
    fetch("no-such-item").andExpect(status().isNotFound());
    createItem(3);
    jdbc.update("UPDATE inventory SET item_id = 'no-such-item' WHERE item_id = ?", item);

    fetch("no-such-item").andExpect(status().isOk()).andExpect(jsonPath("$.available").value(3));
    jdbc.update("DELETE FROM inventory WHERE item_id = 'no-such-item'");
  }

  @Test
  void servesTheLastKnownAvailabilityWhenTheDatabaseIsDown() throws Exception {
    createItem(10);
    fetch(item).andExpect(jsonPath("$.available").value(10));
    Thread.sleep(1700);
    doThrow(new DataAccessResourceFailureException("connection refused"))
        .when(items)
        .findById(any());

    fetch(item)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(10))
        .andExpect(header().string("X-Cache", "stale"))
        .andExpect(header().string(HttpHeaders.WARNING, "110 - \"Response is Stale\""));
    // An item that was never read has nothing to fall back to
    fetch("never-read").andExpect(status().is5xxServerError());
  }

  @Test
  void aFreshAnswerIsNotMarkedStale() throws Exception {
    createItem(10);

    fetch(item).andExpect(header().doesNotExist("X-Cache"));
  }

  @Test
  void warmsTheBusiestItemsFirst() throws Exception {
    createItem(10);
    var quiet = item;
    var busy = "busy-" + UUID.randomUUID();
    jdbc.update(
        "INSERT INTO inventory (item_id, name, total_capacity, price_minor, event_date)"
            + " VALUES (?, 'Busy', 50, 100, '2026-06-01T18:00:00Z')",
        busy);
    for (var i = 0; i < 3; i++) {
      http.perform(
              post("/api/v1/inventory/{id}/reserve", busy)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"bookingId\":\"" + UUID.randomUUID() + "\",\"quantity\":1}"))
          .andExpect(status().isOk());
    }

    // The ranking is a materialized view: the reservations count once it is refreshed
    assertThat(popularity.refresh()).isEqualTo(1);
    assertThat(items.mostBooked(1)).extracting("itemId").containsExactly(busy);
    assertThat(availability.warm(1000)).isGreaterThanOrEqualTo(2);
    assertThat(availability.cache()).isEqualTo("inventory-availability");
    assertThat(quiet).isNotEqualTo(busy);
  }

  @Test
  void aWarmedItemIsAHitOnTheFirstRead() throws Exception {
    createItem(10);
    availability.warm(100_000);
    var before = hits();

    fetch(item).andExpect(status().isOk());

    assertThat(hits()).isGreaterThan(before);
  }

  @Test
  void mostReadsAreHits() throws Exception {
    createItem(10);
    var hitsBefore = hits();
    var missesBefore = misses();

    for (var i = 0; i < 20; i++) {
      fetch(item).andExpect(status().isOk());
    }

    var hits = hits() - hitsBefore;
    var misses = misses() - missesBefore;
    assertThat(hits / (hits + misses)).isGreaterThanOrEqualTo(0.8);
  }

  @Test
  void aFailureToRefreshNeverFailsTheChange() throws Exception {
    createItem(10);
    var booking = UUID.randomUUID();

    call("/api/v1/inventory/{id}/reserve", "{\"bookingId\":\"" + booking + "\",\"quantity\":1}");
    // The confirm reads the item again to refresh; make that read fail
    doThrow(new DataAccessResourceFailureException("down")).when(items).findById(any());
    call("/api/v1/inventory/{id}/confirm", "{\"bookingId\":\"" + booking + "\"}");

    assertCounters(10, 0, 1);
  }

  private double hits() {
    return count("l1") + count("l2");
  }

  private double misses() {
    return count("miss");
  }

  private double count(String result) {
    var counter =
        meters
            .find("platform.cache.requests")
            .tags("cache", "inventory-availability", "result", result)
            .counter();
    return counter == null ? 0 : counter.count();
  }
}
