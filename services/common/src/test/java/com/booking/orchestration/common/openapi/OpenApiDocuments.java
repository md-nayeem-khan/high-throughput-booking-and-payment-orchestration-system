package com.booking.orchestration.common.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Keeps docs/openapi/&lt;service&gt;.json equal to what the service publishes at /v3/api-docs, so
 * the committed documents (Swagger UI, Postman, reviews of API changes) cannot drift from the code.
 * Run the tests with {@code -Dopenapi.update=true} to write the documents after an API change.
 *
 * <p>Shared with the services through the common module's test-jar.
 */
public final class OpenApiDocuments {

  public static final String UPDATE_PROPERTY = "openapi.update";

  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(SerializationFeature.INDENT_OUTPUT)
          .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  private OpenApiDocuments() {}

  /** Compares the published document with the committed one, or writes it when asked to. */
  public static void verify(String service, String published) throws IOException {
    var file = directory().resolve(service + ".json");
    var expected = normalize(published);
    if (Boolean.getBoolean(UPDATE_PROPERTY)) {
      Files.createDirectories(file.getParent());
      Files.writeString(file, expected, StandardCharsets.UTF_8);
      return;
    }
    assertThat(file)
        .as(
            "docs/openapi/%s.json is missing: run the tests with -D%s=true",
            service, UPDATE_PROPERTY)
        .exists();
    var committed = normalize(Files.readString(file, StandardCharsets.UTF_8));
    assertThat(committed)
        .as(
            "The API of %s changed: run its tests with -D%s=true and commit docs/openapi/%s.json",
            service, UPDATE_PROPERTY, service)
        .isEqualTo(expected);
  }

  static String normalize(String json) throws IOException {
    JsonNode tree = JSON.readTree(json);
    // Through a map, so that every object's keys come out sorted
    Object sorted = JSON.treeToValue(tree, Object.class);
    return JSON.writeValueAsString(sorted).replace("\r\n", "\n") + "\n";
  }

  /** docs/openapi of the repository, found from the module the tests run in. */
  static Path directory() {
    var dir = Path.of("").toAbsolutePath();
    while (dir != null) {
      if (Files.isDirectory(dir.resolve("docs")) && Files.isDirectory(dir.resolve("services"))) {
        return dir.resolve("docs").resolve("openapi");
      }
      dir = dir.getParent();
    }
    throw new IllegalStateException("Cannot find the repository's docs directory");
  }
}
