package com.booking.orchestration.common.testapp;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Component;

import com.booking.orchestration.common.resilience.DatabaseRetry;

/** A data access method whose first calls fail with a deadlock, as the database may. */
@Component
public class FlakyDao {

  private final AtomicInteger calls = new AtomicInteger();
  private volatile int failures;

  /** Starts over: the next {@code failing} calls fail. */
  public void reset(int failing) {
    calls.set(0);
    failures = failing;
  }

  public int calls() {
    return calls.get();
  }

  @DatabaseRetry
  public String load() {
    if (calls.incrementAndGet() <= failures) {
      throw new CannotAcquireLockException("deadlock detected");
    }
    return "loaded";
  }
}
