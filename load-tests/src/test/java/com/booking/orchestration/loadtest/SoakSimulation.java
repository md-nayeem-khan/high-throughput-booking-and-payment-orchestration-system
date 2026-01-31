package com.booking.orchestration.loadtest;

import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;

import java.time.Duration;

import io.gatling.javaapi.core.Simulation;

/** Soak: 5,000 concurrent users for one hour. Finds leaks and drift: connection pools, memory, outbox backlog, and latency creeping up. */
public class SoakSimulation extends Simulation {

  {
    setUp(Targets.journey("SoakSimulation").injectClosed(constantConcurrentUsers(Targets.users(5_000)).during(Duration.ofHours(1))))
        .protocols(Targets.protocol())
        .assertions(Targets.criteria());
  }
}
