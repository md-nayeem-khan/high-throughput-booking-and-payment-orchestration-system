package com.booking.orchestration.loadtest;

import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;

import java.time.Duration;

import io.gatling.javaapi.core.Simulation;

/** Spike: from 0 to 10,000 concurrent users in one minute, then back down; the system must not fall over and must recover. */
public class SpikeSimulation extends Simulation {

  {
    setUp(Targets.journey("SpikeSimulation").injectClosed(rampConcurrentUsers(0).to(Targets.users(10_000)).during(Duration.ofMinutes(1)), rampConcurrentUsers(Targets.users(10_000)).to(Targets.users(100)).during(Duration.ofMinutes(1)), constantConcurrentUsers(Targets.users(100)).during(Duration.ofMinutes(2))))
        .protocols(Targets.protocol())
        .assertions(Targets.criteria());
  }
}
