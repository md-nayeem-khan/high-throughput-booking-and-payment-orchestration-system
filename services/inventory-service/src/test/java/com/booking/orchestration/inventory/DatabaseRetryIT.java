package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.CannotAcquireLockException;

import com.booking.orchestration.inventory.domain.Inventory;
import com.booking.orchestration.inventory.service.AvailabilityCache;
import com.booking.orchestration.inventory.service.InventoryService;

/** A deadlock or lock timeout in the database is repeated, up to 3 tries, instead of failing. */
class DatabaseRetryIT extends IntegrationTestBase {

  @Autowired InventoryService service;
  @SpyBean AvailabilityCache cache;

  @AfterEach
  void restore() {
    org.mockito.Mockito.reset(cache);
  }

  private AtomicInteger failFirst(int failures) {
    var calls = new AtomicInteger();
    var testThread = Thread.currentThread();
    doAnswer(
            call -> {
              // The cache warm-up and the expiry sweep refresh items too, on threads of their own
              if (Thread.currentThread() != testThread
                  || !item.equals(call.<Inventory>getArgument(0).getItemId())) {
                return call.callRealMethod();
              }
              if (calls.incrementAndGet() <= failures) {
                throw new CannotAcquireLockException("deadlock detected");
              }
              return call.callRealMethod();
            })
        .when(cache)
        .refresh(any(Inventory.class));
    return calls;
  }

  @Test
  void aTransientFailureIsRepeatedUntilItPasses() {
    createItem(10);
    var calls = failFirst(2);

    var hold = service.reserve(UUID.randomUUID(), item, 2);

    assertThat(hold.unitPriceMinor()).isEqualTo(250);
    assertThat(calls).hasValue(3);
    assertCounters(10, 2, 0);
  }

  @Test
  void itGivesUpAfterThreeTries() {
    createItem(10);
    var calls = failFirst(100);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> service.reserve(UUID.randomUUID(), item, 2))
        .isInstanceOf(CannotAcquireLockException.class);

    assertThat(calls).hasValue(3);
    // The hold was made by the first try and is kept: a repeat of the call finds it
    assertCounters(10, 2, 0);
  }
}
