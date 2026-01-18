package com.booking.orchestration.inventory;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.domain.InventoryRepository;

/** Capacity changes that lose the version race a given number of times. */
class CapacityRetryIT extends IntegrationTestBase {

  private static final int MAX_ATTEMPTS = 5;

  @SpyBean private InventoryRepository items;
  @Autowired private MockMvc http;

  @Test
  void retriesUntilItWins() throws Exception {
    createItem(10);
    doThrow(conflict())
        .doThrow(conflict())
        // Mockito cannot call through to a repository's own method, so save by another one
        .doAnswer(call -> items.saveAllAndFlush(List.of(call.<Inventory>getArgument(0))).get(0))
        .when(items)
        .saveAndFlush(any());

    changeCapacity().andExpect(status().isOk());

    verify(items, times(3)).saveAndFlush(any());
    assertCounters(20, 0, 0);
  }

  @Test
  void givesUpEventually() throws Exception {
    createItem(10);
    doThrow(conflict()).when(items).saveAndFlush(any());

    changeCapacity()
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
        .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
        .andExpect(jsonPath("$.retryable").value(true));

    verify(items, times(MAX_ATTEMPTS)).saveAndFlush(any());
    assertCounters(10, 0, 0);
  }

  @Test
  void neitherRetriesNorRevealsOtherFaults() throws Exception {
    createItem(10);
    doThrow(new IllegalStateException("secret")).when(items).saveAndFlush(any());

    changeCapacity()
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
        .andExpect(content().string(not(containsString("secret"))));

    verify(items, times(1)).saveAndFlush(any());
  }

  private ResultActions changeCapacity() throws Exception {
    return http.perform(
        put("/api/v1/admin/inventory/{itemId}/capacity", item)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor("root", "ADMIN"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"totalCapacity\":20}"));
  }

  private ObjectOptimisticLockingFailureException conflict() {
    return new ObjectOptimisticLockingFailureException(Inventory.class, item);
  }
}
