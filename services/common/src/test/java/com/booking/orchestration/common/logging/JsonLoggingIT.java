package com.booking.orchestration.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * With the "json" profile every log line is one JSON object that Logstash can read. The logging
 * system is configured here by hand, as at the start of a service, so that other tests that ran in
 * the same JVM do not decide which configuration is in force.
 */
@ExtendWith(OutputCaptureExtension.class)
class JsonLoggingIT {

  private final ObjectMapper json = new ObjectMapper();
  private final LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());

  private void configure(String... profiles) {
    var environment = new MockEnvironment().withProperty("spring.application.name", "json-demo");
    environment.setActiveProfiles(profiles);
    logging.cleanUp();
    logging.beforeInitialize();
    logging.initialize(new LoggingInitializationContext(environment), null, null);
  }

  @BeforeEach
  void useJson() {
    configure("json");
  }

  @AfterEach
  void restore() {
    configure();
    MDC.clear();
    // Left behind by the configuration above, and shown by the lines of tests that follow
    System.clearProperty("LOGGED_APPLICATION_NAME");
  }

  private String lineWith(CapturedOutput output, String text) {
    return Arrays.stream(output.getOut().split("\\R"))
        .filter(line -> line.contains(text))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No line with " + text + " in: " + output.getOut()));
  }

  @Test
  void aLineIsOneJsonObjectWithTheContextAsFields(CapturedOutput output) throws Exception {
    MDC.put("correlationId", "order-42");
    MDC.put("traceId", "0af7651916cd43dd8448eb211c80319c");

    LoggerFactory.getLogger("demo.Orders").warn("Hold {} expired", "b-1");

    var event = json.readTree(lineWith(output, "Hold b-1 expired"));
    assertThat(event.path("message").asText()).isEqualTo("Hold b-1 expired");
    assertThat(event.path("level").asText()).isEqualTo("WARN");
    assertThat(event.path("logger_name").asText()).isEqualTo("demo.Orders");
    assertThat(event.path("service").asText()).isEqualTo("json-demo");
    assertThat(event.path("correlationId").asText()).isEqualTo("order-42");
    assertThat(event.path("traceId").asText()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
    assertThat(event.path("@timestamp").asText()).isNotBlank();
  }

  @Test
  void aFailureCarriesItsStackTraceInOneField(CapturedOutput output) throws Exception {
    LoggerFactory.getLogger("demo.Orders").error("Failed", new IllegalStateException("boom"));

    var event = json.readTree(lineWith(output, "\"message\":\"Failed\""));
    assertThat(event.path("stack_trace").asText()).contains("IllegalStateException: boom");
  }

  @Test
  void withoutTheProfileTheLineIsText(CapturedOutput output) {
    configure();
    MDC.put("correlationId", "order-43");

    LoggerFactory.getLogger("demo.Orders").info("Plain line");

    assertThat(lineWith(output, "Plain line")).doesNotStartWith("{");
  }
}
