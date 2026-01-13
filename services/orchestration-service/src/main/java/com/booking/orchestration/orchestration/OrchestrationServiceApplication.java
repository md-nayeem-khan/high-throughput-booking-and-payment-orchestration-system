package com.booking.orchestration.orchestration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Orchestration service: saga execution and compensation. */
@SpringBootApplication
public class OrchestrationServiceApplication {

  public static void main(String[] args) {
    SpringApplication.run(OrchestrationServiceApplication.class, args);
  }
}
