package com.booking.orchestration.common.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import com.booking.orchestration.common.CommonTestApplication;

/** A call from one service to another stays in one trace and keeps its correlation id. */
@SpringBootTest(
    classes = CommonTestApplication.class,
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "management.tracing.enabled=true",
      "management.tracing.sampling.probability=1.0",
      // Nothing listens here: the spans are simply dropped
      "management.otlp.tracing.endpoint=http://localhost:1/v1/traces"
    })
@AutoConfigureObservability
class TracingIT {

  @Autowired TestRestTemplate http;

  private Map<String, Map<String, String>> call(HttpHeaders headers) {
    return http.exchange(
            "/demo/call",
            HttpMethod.GET,
            new HttpEntity<>(headers),
            new ParameterizedTypeReference<Map<String, Map<String, String>>>() {})
        .getBody();
  }

  @Test
  void theCalledServiceJoinsTheTraceOfItsCaller() {
    var body = call(new HttpHeaders());

    var caller = body.get("caller");
    var callee = body.get("callee");
    assertThat(caller.get("traceId")).hasSize(32);
    assertThat(callee.get("traceId")).isEqualTo(caller.get("traceId"));
    assertThat(callee.get("traceparent")).contains(caller.get("traceId"));
  }

  @Test
  void theCorrelationIdIsPassedOn() {
    var headers = new HttpHeaders();
    headers.set("X-Correlation-Id", "order-42");

    var body = call(headers);

    assertThat(body.get("caller").get("correlationId")).isEqualTo("order-42");
    assertThat(body.get("callee").get("correlationId")).isEqualTo("order-42");
  }

  @Test
  void theResponseNamesTheCorrelationId() {
    var response = http.getForEntity("/demo/where", String.class);

    assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
  }
}
