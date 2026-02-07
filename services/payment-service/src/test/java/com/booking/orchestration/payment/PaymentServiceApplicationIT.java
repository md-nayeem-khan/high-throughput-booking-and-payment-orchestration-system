package com.booking.orchestration.payment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.booking.orchestration.common.openapi.OpenApiDocuments;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@Testcontainers
class PaymentServiceApplicationIT {

  @Container @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  @Autowired private TestRestTemplate http;

  @Test
  void startsAgainstPostgresAndExposesMetrics() {
    var metrics = http.getForEntity("/actuator/prometheus", String.class);

    assertThat(metrics.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(metrics.getBody()).contains("hikaricp_connections_max");
  }

  @Test
  void exposesTheGatewayResilienceMetrics() {
    var metrics = http.getForEntity("/actuator/prometheus", String.class).getBody();

    assertThat(metrics)
        .contains("resilience4j_circuitbreaker_state")
        .contains("name=\"paymentGateway\"")
        .contains("resilience4j_bulkhead_queue_capacity")
        .contains("resilience4j_retry_calls");
  }

  /** The committed docs/openapi/payment-service.json is what the service publishes. */
  @Test
  void publishesTheCommittedOpenApiDocument() throws Exception {
    var document = http.getForEntity("/v3/api-docs", String.class);

    assertThat(document.getStatusCode()).isEqualTo(HttpStatus.OK);
    OpenApiDocuments.verify("payment-service", document.getBody());
  }
}
