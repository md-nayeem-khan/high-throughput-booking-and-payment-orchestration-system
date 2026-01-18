package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;

import com.booking.orchestration.inventory.domain.InventoryRepository;
import com.booking.orchestration.inventory.error.ErrorCode;
import com.booking.orchestration.inventory.error.InventoryException;
import com.booking.orchestration.inventory.service.InventoryService;
import com.booking.orchestration.inventory.service.ReleaseReason;

class InventoryConcurrencyIT extends IntegrationTestBase {

  private static final int CALLS = 40;

  @Autowired private InventoryService service;
  @Autowired private InventoryRepository items;

  @Test
  void neverOversells() throws Exception {
    createItem(15);

    var results = race(i -> service.reserve(UUID.randomUUID(), item, 2));

    assertThat(results.stream().filter("OK"::equals)).hasSize(7);
    assertThat(results.stream().filter("SOLD_OUT"::equals)).hasSize(CALLS - 7);
    assertCounters(15, 14, 0);
  }

  @Test
  void reservesOnceForSimultaneousRepetitions() throws Exception {
    createItem(100);
    var booking = UUID.randomUUID();

    var results = race(i -> service.reserve(booking, item, 1));

    assertThat(results).containsOnly("OK");
    assertCounters(100, 1, 0);
  }

  @Test
  void eitherConfirmsOrReleases() throws Exception {
    createItem(10);
    var booking = UUID.randomUUID();
    service.reserve(booking, item, 3);

    race(
        i -> {
          if (i % 2 == 0) {
            service.confirm(booking, item);
          } else {
            service.release(booking, item, ReleaseReason.EXPIRY);
          }
          return null;
        });

    assertCounters(10, 0, "CONFIRMED".equals(statusOf(booking)) ? 3 : 0);
  }

  @Test
  void keepsReservationsMadeDuringACapacityChange() throws Exception {
    createItem(100);

    var results =
        race(
            i ->
                i == 0
                    ? service.changeCapacity(item, 200)
                    : service.reserve(UUID.randomUUID(), item, 1));

    assertThat(results).containsOnly("OK");
    assertCounters(200, CALLS - 1, 0);
  }

  @Test
  void refusesACapacityChangeBasedOnOldCounters() {
    createItem(10);
    var stale = items.findById(item).orElseThrow();
    service.reserve(UUID.randomUUID(), item, 8);
    stale.changeCapacity(5, Instant.now()); // fine by the old counters

    assertThatThrownBy(() -> items.saveAndFlush(stale))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertCounters(10, 8, 0);
  }

  @FunctionalInterface
  private interface Call {
    Object run(int index);
  }

  /** Runs the calls at the same time and returns "OK" or the error code of each. */
  private static List<String> race(Call call) throws Exception {
    var executor = Executors.newFixedThreadPool(CALLS);
    try {
      var start = new CountDownLatch(1);
      List<Future<Object>> futures = new ArrayList<>();
      for (int i = 0; i < CALLS; i++) {
        var index = i;
        Callable<Object> task =
            () -> {
              start.await();
              return call.run(index);
            };
        futures.add(executor.submit(task));
      }
      start.countDown();
      List<String> results = new ArrayList<>();
      for (var future : futures) {
        results.add(resultOf(future));
      }
      return results;
    } finally {
      executor.shutdownNow();
    }
  }

  private static String resultOf(Future<Object> future) throws Exception {
    try {
      future.get();
      return "OK";
    } catch (ExecutionException e) {
      if (e.getCause() instanceof InventoryException refusal) {
        ErrorCode code = refusal.getCode();
        return code.name();
      }
      throw e;
    }
  }
}
