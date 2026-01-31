package com.booking.orchestration.loadtest;

import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;

import java.time.Duration;

import io.gatling.javaapi.core.Simulation;

/** Peak load: 10,000 concurrent users for 5 minutes, after a 1-minute ramp so the first second is not an artificial spike. */
public class PeakLoadSimulation extends Simulation {

  {
    setUp(Targets.journey("PeakLoadSimulation").injectClosed(rampConcurrentUsers(0).to(Targets.users(10_000)).during(Duration.ofMinutes(1)), constantConcurrentUsers(Targets.users(10_000)).during(Duration.ofMinutes(5))))
        .protocols(Targets.protocol())
        .assertions(Targets.criteria());
  }
}
