package com.booking.orchestration.common.health;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import com.booking.orchestration.common.CommonTestApplication;

/** The Kubernetes probes that the platform defaults switch on. */
@SpringBootTest(classes = CommonTestApplication.class)
@AutoConfigureMockMvc
@DirtiesContext
class HealthProbesIT {

  @Autowired MockMvc http;
  @Autowired ApplicationContext context;

  @Test
  void livenessIsUp() throws Exception {
    http.perform(get("/actuator/health/liveness"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }

  @Test
  void readinessFollowsWhetherTheServiceTakesTraffic() throws Exception {
    http.perform(get("/actuator/health/readiness")).andExpect(status().isOk());

    AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
    http.perform(get("/actuator/health/readiness"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.status").value("OUT_OF_SERVICE"));
    // Liveness is not affected: the process is fine, it just must not get requests
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());

    AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
    http.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
  }

  @Test
  void theDependenciesGroupNamesWhatItChecks() throws Exception {
    // Whether it is UP depends on a Redis being reachable, which this test does not provide; what
    // counts is that the group lists the dependency by name
    http.perform(get("/actuator/health/dependencies"))
        .andExpect(jsonPath("$.components.redis.status").exists());
  }
}
