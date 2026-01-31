package com.booking.orchestration.loadtest;

import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;

import java.time.Duration;

import io.gatling.javaapi.core.Simulation;

/** Normal load: 1,000 concurrent users for 10 minutes. */
public class NormalLoadSimulation extends Simulation {

  {
    setUp(Targets.journey("NormalLoadSimulation").injectClosed(constantConcurrentUsers(Targets.users(1_000)).during(Duration.ofMinutes(10))))
        .protocols(Targets.protocol())
        .assertions(Targets.criteria());
  }
}
