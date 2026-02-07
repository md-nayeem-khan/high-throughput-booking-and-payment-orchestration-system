package com.booking.orchestration.common.openapi;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.ExternalDocumentation;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.servers.Server;

/**
 * Adds what every service's document shares: the usage guidelines, the {@code Problem} schema with
 * an example for each error code a response names, the meaning of the idempotency and version
 * headers, and the servers.
 */
public final class PlatformOpenApiCustomizer implements OpenApiCustomizer {

  static final String PROBLEM_JSON = "application/problem+json";
  static final String PROBLEM_SCHEMA = "Problem";
  static final String RETRY_AFTER = "Retry-After";
  static final String IDEMPOTENT_REPLAY = "Idempotent-Replay";
  static final String IDEMPOTENCY_KEY = "Idempotency-Key";
  static final String CONTRACT_URL =
      "https://github.com/md-nayeem-khan/high-throughput-booking-and-payment-orchestration-system"
          + "/blob/main/docs/api-contract.md";

  private static final Pattern CODE = Pattern.compile("\\b[A-Z][A-Z_]{3,}\\b");

  private final OpenApiProperties properties;
  private final String guidelines;

  public PlatformOpenApiCustomizer(OpenApiProperties properties) {
    this.properties = properties;
    this.guidelines = read("openapi/api-guidelines.md");
  }

  @Override
  public void customise(OpenAPI api) {
    if (!properties.servers().isEmpty()) {
      api.setServers(
          properties.servers().stream()
              .map(server -> new Server().url(server.url()).description(server.description()))
              .toList());
    }
    describe(api);
    if (api.getComponents() == null) {
      api.setComponents(new Components());
    }
    api.getComponents()
        .addSchemas(PROBLEM_SCHEMA, problemSchema())
        .addHeaders(
            RETRY_AFTER,
            new Header()
                .description("Seconds to wait before repeating the request")
                .schema(new IntegerSchema().example(2)))
        .addHeaders(
            IDEMPOTENT_REPLAY,
            new Header()
                .description(
                    "`true` when this is the stored response of an earlier request with the"
                        + " same Idempotency-Key")
                .schema(new BooleanSchema()));
    if (api.getPaths() != null) {
      api.getPaths()
          .forEach(
              (path, item) ->
                  item.readOperations().forEach(operation -> customise(path, operation)));
    }
  }

  private void describe(OpenAPI api) {
    var info = api.getInfo() == null ? new Info().version("v1") : api.getInfo();
    var description = info.getDescription();
    info.setDescription(
        (description == null || description.isBlank() ? "" : description.strip() + "\n\n")
            + guidelines.strip());
    if (info.getLicense() == null) {
      info.setLicense(new License().name("MIT"));
    }
    api.setInfo(info);
    if (api.getExternalDocs() == null) {
      api.setExternalDocs(
          new ExternalDocumentation().description("The API contract").url(CONTRACT_URL));
    }
  }

  /** Header names are ASCII and compared without case (RFC 9110). */
  private static boolean isHeader(Parameter parameter, String name) {
    return parameter.getName() != null
        && String.CASE_INSENSITIVE_ORDER.compare(parameter.getName(), name) == 0;
  }

  private void customise(String path, Operation operation) {
    var idempotent = false;
    for (Parameter parameter : nullSafe(operation.getParameters())) {
      if (!"header".equals(parameter.getIn())) {
        continue;
      }
      if (isHeader(parameter, IDEMPOTENCY_KEY)) {
        idempotent = true;
        parameter
            .description(
                "A new random value (a UUID) per logical operation. Repeat it, with the same"
                    + " body, to retry safely: the operation runs at most once.")
            .example("5b0b8a0e-7c62-4d43-9f55-1f1f0c3c7a11");
        if (parameter.getSchema() != null) {
          parameter.getSchema().maxLength(100);
        }
      } else if (isHeader(parameter, "If-Match")) {
        parameter
            .description(
                "The ETag of the booking as you last saw it; the call fails with 412 if it has"
                    + " changed since")
            .example("\"3\"");
      }
    }
    if (operation.getResponses() == null) {
      return;
    }
    for (var entry : operation.getResponses().entrySet()) {
      var status = entry.getKey();
      var response = entry.getValue();
      if (idempotent && status.startsWith("2")) {
        response.addHeaderObject(
            IDEMPOTENT_REPLAY, new Header().$ref("#/components/headers/" + IDEMPOTENT_REPLAY));
      }
      describeProblem(path, status, response);
    }
  }

  private void describeProblem(String path, String status, ApiResponse response) {
    if (response.getContent() == null || !response.getContent().containsKey(PROBLEM_JSON)) {
      return;
    }
    var media = response.getContent().get(PROBLEM_JSON);
    media.setSchema(new Schema<>().$ref("#/components/schemas/" + PROBLEM_SCHEMA));
    var errors = errorsOf(status, response.getDescription());
    var examples = new LinkedHashMap<String, Example>();
    for (var error : errors) {
      examples.put(error.name(), new Example().summary(error.title()).value(example(error, path)));
    }
    if (!examples.isEmpty()) {
      media.setExamples(examples);
    }
    if (errors.stream().anyMatch(ApiError::retryable)) {
      response.addHeaderObject(
          RETRY_AFTER, new Header().$ref("#/components/headers/" + RETRY_AFTER));
    }
  }

  /** The codes a response's description names, or the usual one of its status. */
  static Set<ApiError> errorsOf(String status, String description) {
    var errors = new LinkedHashSet<ApiError>();
    if (description != null) {
      var matcher = CODE.matcher(description);
      while (matcher.find()) {
        ApiError.named(matcher.group()).ifPresent(errors::add);
      }
    }
    if (errors.isEmpty() && status.chars().allMatch(Character::isDigit)) {
      ApiError.forStatus(Integer.parseInt(status)).ifPresent(errors::add);
    }
    return errors;
  }

  static Map<String, Object> example(ApiError error, String path) {
    var problem = new LinkedHashMap<String, Object>();
    problem.put("type", error.type());
    problem.put("title", error.title());
    problem.put("status", error.status());
    problem.put("code", error.name());
    problem.put("detail", error.exampleDetail());
    problem.put("instance", path);
    problem.put("requestId", "req-7f3a9c12");
    problem.put("retryable", error.retryable());
    return problem;
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  static Schema<?> problemSchema() {
    var codes = new StringSchema();
    codes.setEnum(Arrays.stream(ApiError.values()).map(Enum::name).toList());
    Map<String, Schema> fields = new LinkedHashMap<>();
    fields.put(
        "type",
        new StringSchema()
            .format("uri")
            .description("Identifies the kind of problem; one per code"));
    fields.put("title", new StringSchema().description("Short, human-readable; may change"));
    fields.put("status", new IntegerSchema().description("The HTTP status"));
    fields.put(
        "code",
        codes.description("Machine-stable error code: the part of the error to program against"));
    fields.put("detail", new StringSchema().description("What happened, for people"));
    fields.put(
        "instance", new StringSchema().format("uri-reference").description("The request path"));
    fields.put(
        "requestId",
        new StringSchema().description("The request's X-Request-Id; quote it to support"));
    fields.put(
        "retryable",
        new BooleanSchema()
            .description("Whether the same request may succeed later (after Retry-After)"));
    fields.put(
        "booking",
        new ObjectSchema()
            .description("INVALID_STATE from the Booking Service: the booking as it is now"));
    var schema = new ObjectSchema().description("An error, as RFC 7807 problem details");
    schema.setProperties(fields);
    schema.setRequired(new ArrayList<>(List.of("type", "title", "status", "code")));
    return schema;
  }

  private static <T> List<T> nullSafe(List<T> list) {
    return list == null ? List.of() : list;
  }

  /**
   * The resource as text, with LF line ends: a Windows checkout gives the file CRLF, which would
   * otherwise end up in the published document and differ from the committed one.
   */
  static String read(String resource) {
    try (var in = new ClassPathResource(resource).getInputStream()) {
      return StreamUtils.copyToString(in, StandardCharsets.UTF_8).replace("\r\n", "\n");
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read " + resource, e);
    }
  }
}
