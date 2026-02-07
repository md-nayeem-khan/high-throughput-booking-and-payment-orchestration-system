package com.booking.orchestration.inventory;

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

@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      "JWT_ISSUER=https://idp.test",
      // Never called: no request here carries a token
      "JWT_JWK_SET_URI=http://localhost:1/jwks"
    })
@AutoConfigureObservability(tracing = false)
@Testcontainers
class InventoryServiceApplicationIT {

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
  void exposesTheResilienceMetrics() {
    var metrics = http.getForEntity("/actuator/prometheus", String.class);

    assertThat(metrics.getBody())
        .contains("resilience4j_retry_calls")
        .contains("name=\"database\"");
  }

  /** The committed docs/openapi/inventory-service.json is what the service publishes. */
  @Test
  void publishesTheCommittedOpenApiDocument() throws Exception {
    var document = http.getForEntity("/v3/api-docs", String.class);

    assertThat(document.getStatusCode()).isEqualTo(HttpStatus.OK);
    OpenApiDocuments.verify("inventory-service", document.getBody());
  }
}
