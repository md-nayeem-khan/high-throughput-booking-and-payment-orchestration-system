package com.booking.orchestration.common.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.booking.orchestration.common.CommonTestApplication;

/** What every service publishes for Prometheus without any configuration of its own. */
@SpringBootTest(
    classes = CommonTestApplication.class,
    properties = "spring.application.name=metrics-demo")
@AutoConfigureMockMvc
@AutoConfigureObservability
class MetricsIT {

  @Autowired MockMvc http;

  private String scrape() throws Exception {
    return http.perform(get("/actuator/prometheus"))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void requestsAreTimedWithBucketsAroundTheSlos() throws Exception {
    http.perform(get("/demo/slow").param("millis", "1")).andExpect(status().isOk());

    var text = scrape();

    assertThat(text)
        .contains("http_server_requests_seconds_bucket")
        .contains("le=\"0.3\"")
        .contains("uri=\"/demo/slow\"");
  }

  @Test
  void everySeriesNamesItsService() throws Exception {
    assertThat(scrape()).contains("application=\"metrics-demo\"");
  }
}
