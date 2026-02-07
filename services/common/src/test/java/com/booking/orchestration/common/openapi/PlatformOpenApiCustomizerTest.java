package com.booking.orchestration.common.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;

class PlatformOpenApiCustomizerTest {

  private static final String PROBLEM = PlatformOpenApiCustomizer.PROBLEM_JSON;

  private final PlatformOpenApiCustomizer customizer =
      new PlatformOpenApiCustomizer(
          new OpenApiProperties(
              List.of(
                  new OpenApiProperties.Server("http://localhost:8001", "directly"),
                  new OpenApiProperties.Server("http://localhost:8000", "gateway"))));

  @Test
  void setsTheServersInTheirOrder() {
    var api = api(new Operation());

    customizer.customise(api);

    assertThat(api.getServers())
        .extracting(server -> server.getUrl())
        .containsExactly("http://localhost:8001", "http://localhost:8000");
  }

  @Test
  void keepsSpringdocsServerWhenNoneIsConfigured() {
    var api = api(new Operation());

    new PlatformOpenApiCustomizer(new OpenApiProperties(null)).customise(api);

    assertThat(api.getServers()).isNull();
  }

  @Test
  void readsTheGuidelinesWithLfLineEndsWhateverTheCheckoutGaveThem() {
    assertThat(PlatformOpenApiCustomizer.read("openapi/api-guidelines.md"))
        .contains("### Idempotency")
        .doesNotContain("\r");
  }

  @Test
  void addsTheGuidelinesAfterTheServicesOwnDescription() {
    var api = api(new Operation());
    api.setInfo(new Info().title("Booking").description("Holds and payments."));

    customizer.customise(api);

    assertThat(api.getInfo().getDescription())
        .startsWith("Holds and payments.\n\n### Authentication")
        .contains("Idempotency-Key", "application/problem+json", "429 RATE_LIMITED");
    assertThat(api.getInfo().getLicense().getName()).isEqualTo("MIT");
    assertThat(api.getExternalDocs().getUrl()).endsWith("docs/api-contract.md");
  }

  @Test
  void definesTheProblemSchemaWithEveryCode() {
    var api = api(new Operation());

    customizer.customise(api);

    var problem = api.getComponents().getSchemas().get("Problem");
    assertThat(problem.getRequired()).containsExactlyInAnyOrder("type", "title", "status", "code");
    var code = (io.swagger.v3.oas.models.media.Schema<?>) problem.getProperties().get("code");
    List<?> codes = code.getEnum();
    assertThat(codes).asList().contains("SOLD_OUT", "RATE_LIMITED", "IDEMPOTENCY_KEY_MISMATCH");
    assertThat(api.getComponents().getHeaders()).containsKeys("Retry-After", "Idempotent-Replay");
  }

  @Test
  void givesEachNamedCodeAnExampleAndRetryableOnesRetryAfter() {
    var operation =
        new Operation()
            .responses(
                new ApiResponses()
                    .addApiResponse(
                        "409", problem("SOLD_OUT, HOLD_LIMIT_EXCEEDED, REQUEST_IN_PROGRESS"))
                    .addApiResponse("404", problem("NOT_FOUND: no such item")));

    customizer.customise(api(operation));

    var conflict = operation.getResponses().get("409");
    var media = conflict.getContent().get(PROBLEM);
    assertThat(media.getSchema().get$ref()).isEqualTo("#/components/schemas/Problem");
    assertThat(media.getExamples())
        .containsOnlyKeys("SOLD_OUT", "HOLD_LIMIT_EXCEEDED", "REQUEST_IN_PROGRESS");
    @SuppressWarnings("unchecked")
    var soldOut = (Map<String, Object>) media.getExamples().get("SOLD_OUT").getValue();
    assertThat(soldOut)
        .containsEntry("status", 409)
        .containsEntry("code", "SOLD_OUT")
        .containsEntry("instance", "/api/v1/things")
        .containsEntry("retryable", false)
        .containsEntry("type", "https://api.example.com/errors/sold-out");
    assertThat(conflict.getHeaders()).containsKey("Retry-After");
    assertThat(operation.getResponses().get("404").getHeaders()).isNull();
  }

  @Test
  void usesTheUsualCodeOfAStatusWhenTheDescriptionNamesNone() {
    assertThat(PlatformOpenApiCustomizer.errorsOf("503", "The service is down"))
        .containsExactly(ApiError.SERVICE_UNAVAILABLE);
    assertThat(PlatformOpenApiCustomizer.errorsOf("default", "whatever")).isEmpty();
    assertThat(PlatformOpenApiCustomizer.errorsOf("409", null)).containsExactly(ApiError.SOLD_OUT);
  }

  @Test
  void leavesResponsesWithoutProblemsAlone() {
    var ok = new ApiResponse().description("OK");
    var json =
        new ApiResponse()
            .description("Booked")
            .content(new Content().addMediaType("application/json", new MediaType()));
    var operation =
        new Operation()
            .responses(new ApiResponses().addApiResponse("200", ok).addApiResponse("201", json));

    customizer.customise(api(operation));

    assertThat(ok.getContent()).isNull();
    assertThat(json.getContent().get("application/json").getSchema()).isNull();
  }

  @Test
  void explainsTheIdempotencyAndVersionHeadersAndMarksReplays() {
    var key = new Parameter().in("header").name("Idempotency-Key").schema(new StringSchema());
    var ifMatch = new Parameter().in("header").name("If-Match").schema(new StringSchema());
    var query = new Parameter().in("query").name("Idempotency-Key");
    var operation =
        new Operation()
            .parameters(List.of(key, ifMatch, query))
            .responses(
                new ApiResponses()
                    .addApiResponse("201", new ApiResponse().description("Created"))
                    .addApiResponse("400", problem("IDEMPOTENCY_KEY_REQUIRED")));

    customizer.customise(api(operation));

    assertThat(key.getDescription()).contains("at most once");
    assertThat(key.getSchema().getMaxLength()).isEqualTo(100);
    assertThat(ifMatch.getDescription()).contains("412");
    assertThat(query.getDescription()).isNull();
    assertThat(operation.getResponses().get("201").getHeaders()).containsKey("Idempotent-Replay");
    assertThat(operation.getResponses().get("400").getHeaders()).isNull();
  }

  @Test
  void looksErrorsUpByNameAndStatus() {
    assertThat(ApiError.named("RATE_LIMITED")).contains(ApiError.RATE_LIMITED);
    assertThat(ApiError.named("NOPE")).isEmpty();
    assertThat(ApiError.forStatus(429)).contains(ApiError.RATE_LIMITED);
    assertThat(ApiError.forStatus(418)).isEmpty();
  }

  private static ApiResponse problem(String description) {
    return new ApiResponse()
        .description(description)
        .content(new Content().addMediaType(PROBLEM, new MediaType()));
  }

  private static OpenAPI api(Operation operation) {
    return new OpenAPI()
        .paths(new Paths().addPathItem("/api/v1/things", new PathItem().post(operation)));
  }
}
