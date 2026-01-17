package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

class BookingApiIT extends IntegrationTestBase {

  @Test
  void createsAHoldAndShowsIt() throws Exception {
    var created =
        create("k1", "item-1", 2)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
            .andExpect(jsonPath("$.amount.amountMinor").value(500))
            .andExpect(jsonPath("$.amount.currency").value("USD"))
            .andExpect(jsonPath("$.paymentAttemptsRemaining").value(3));
    var id = UUID.fromString(body(created).path("bookingId").asText());
    created.andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/bookings/" + id));

    fetch(id)
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.ETAG, "\"0\""))
        .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
        .andExpect(jsonPath("$.paymentStatus").value("NONE"))
        .andExpect(jsonPath("$.links.payment").value("/api/v1/bookings/" + id + "/payment"));
    assertThat(historyOf(id)).containsExactly("PENDING_PAYMENT");

    jdbc.update("UPDATE bookings SET payment_in_flight = true WHERE id = ?", id);
    fetch(id).andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"));
    cancel("k2", id)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PAYMENT_IN_PROGRESS"));

    // Not stored: the same key works once the attempt has ended
    jdbc.update("UPDATE bookings SET payment_in_flight = false WHERE id = ?", id);
    cancel("k2", id).andExpect(status().isOk());
  }

  @Test
  void replaysTheFirstResponseForARepeatedKey() throws Exception {
    var first = body(create("same", "item-1", 1));

    var repeat =
        create("same", "item-1", 1)
            .andExpect(status().isCreated())
            .andExpect(header().string("Idempotent-Replay", "true"))
            .andExpect(
                header()
                    .string(
                        HttpHeaders.LOCATION,
                        "/api/v1/bookings/" + first.path("bookingId").asText()));

    assertThat(body(repeat)).isEqualTo(first);
    assertThat(bookingCount()).isOne();
    INVENTORY.verify(1, postRequestedFor(urlPathMatching(".*/reserve")));
  }

  @Test
  void rejectsAKeyReusedForAnotherRequest() throws Exception {
    create("k", "item-1", 1).andExpect(status().isCreated());

    expectProblem(create("k", "item-1", 2), 422, "IDEMPOTENCY_KEY_MISMATCH");
  }

  @Test
  void replaysAFinalFailure() throws Exception {
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(409)));
    expectProblem(create("k", "item-1", 1), 409, "SOLD_OUT");
    stubReserve(Instant.now().plusSeconds(600));

    expectProblem(create("k", "item-1", 1), 409, "SOLD_OUT")
        .andExpect(header().string("Idempotent-Replay", "true"));
  }

  @Test
  void retriesWithTheSameBookingIdAfterAnUnclearOutcome() throws Exception {
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(500)));
    expectProblem(create("k", "item-1", 1), 503, "SERVICE_UNAVAILABLE")
        .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"));
    var assigned = resourceIdOf("k");
    stubReserve(Instant.now().plusSeconds(600));

    create("k", "item-1", 1)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.bookingId").value(assigned.toString()));
  }

  @Test
  void refusesAKeyStillBeingWorkedOnUntilItsLeaseRunsOut() throws Exception {
    INVENTORY.stubFor(post(urlPathMatching(".*/reserve")).willReturn(aResponse().withStatus(500)));
    create("k", "item-1", 1);
    setLease("now() + interval '1 minute'");
    stubReserve(Instant.now().plusSeconds(600));

    expectProblem(create("k", "item-1", 1), 409, "REQUEST_IN_PROGRESS")
        .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"));

    setLease("now() - interval '1 second'");
    create("k", "item-1", 1).andExpect(status().isCreated());
  }

  @Test
  void allowsOneHoldPerItemAndThreePerUser() throws Exception {
    book("item-1");
    expectProblem(create("again", "item-1", 1), 409, "HOLD_LIMIT_EXCEEDED");
    book("item-2");
    var third = book("item-3");
    expectProblem(create("fourth", "item-4", 1), 409, "HOLD_LIMIT_EXCEEDED");

    cancel("c", third).andExpect(status().isOk());

    book("item-4");
  }

  @Test
  void holdsTheLimitAgainstConcurrentRequests() throws Exception {
    var attempts =
        IntStream.range(0, 8)
            .mapToObj(i -> CompletableFuture.supplyAsync(() -> statusOfCreate("k" + i)))
            .toList();
    var statuses = new ArrayList<Integer>();
    attempts.forEach(attempt -> statuses.add(attempt.join()));

    assertThat(statuses).containsOnly(201, 409).containsOnlyOnce(201);
    assertThat(bookingCount()).isOne();
  }

  @Test
  void cancelsAndReleasesTheHold() throws Exception {
    var id = book("item-1");

    cancel("c1", id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.statusReason").value("USER_CANCELLED"))
        .andExpect(jsonPath("$.links.payment").doesNotExist());
    cancel("c1", id).andExpect(header().string("Idempotent-Replay", "true"));
    cancel("c2", id).andExpect(status().isOk());

    assertThat(historyOf(id)).containsExactly("PENDING_PAYMENT", "CANCELLED");
    INVENTORY.verify(2, postRequestedFor(urlPathMatching(".*/release")));
  }

  @Test
  void cancelsEvenIfTheReleaseFails() throws Exception {
    var id = book("item-1");
    INVENTORY.stubFor(post(urlPathMatching(".*/release")).willReturn(aResponse().withStatus(500)));

    cancel("c", id).andExpect(status().isOk());
  }

  @Test
  void cancelsOnlyTheVersionNamedByIfMatch() throws Exception {
    var id = book("item-1");

    expectProblem(cancelIfMatch("c1", id, "\"7\""), 412, "PRECONDITION_FAILED");
    expectProblem(cancelIfMatch("c2", id, "abc"), 412, "PRECONDITION_FAILED");
    cancelIfMatch("c3", id, "\"0\"").andExpect(status().isOk());
  }

  @Test
  void refusesToCancelAConfirmedBooking() throws Exception {
    var id = book("item-1");
    jdbc.update("UPDATE bookings SET status = 'CONFIRMED' WHERE id = ?", id);

    expectProblem(cancel("c", id), 409, "INVALID_STATE")
        .andExpect(jsonPath("$.booking.status").value("CONFIRMED"));
    expectProblem(cancel("c", id), 409, "INVALID_STATE")
        .andExpect(jsonPath("$.booking.status").value("CONFIRMED"))
        .andExpect(header().string("Idempotent-Replay", "true"));
  }

  @Test
  void hidesBookingsOfOtherUsers() throws Exception {
    var id = book("item-1");
    var other = "Bearer " + IDP.tokenFor("someone-else-" + user);

    expectProblem(
        http.perform(get("/api/v1/bookings/{id}", id).header(HttpHeaders.AUTHORIZATION, other)),
        404,
        "NOT_FOUND");
    expectProblem(
        http.perform(
            MockMvcRequestBuilders.post("/api/v1/bookings/{id}/cancel", id)
                .header(HttpHeaders.AUTHORIZATION, other)
                .header("Idempotency-Key", "k")),
        404,
        "NOT_FOUND");
  }

  @Test
  void pagesThroughTheHistoryNewestFirst() throws Exception {
    var first = book("item-1");
    var second = book("item-2");
    var third = book("item-3");

    var page = body(perform(get("/api/v1/bookings").param("limit", "2")));
    assertThat(page.path("items").findValuesAsText("bookingId"))
        .containsExactly(third.toString(), second.toString());

    var next =
        body(
            perform(
                get("/api/v1/bookings")
                    .param("limit", "2")
                    .param("cursor", page.path("nextCursor").asText())));
    assertThat(next.path("items").findValuesAsText("bookingId")).containsExactly(first.toString());
    assertThat(next.path("nextCursor").isNull()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"limit=0", "limit=101", "limit=x", "cursor=!!!", "cursor=YWJj", "cursor=YXxi"})
  void rejectsBadPagingParameters(String parameter) throws Exception {
    var parts = parameter.split("=", 2);

    expectProblem(
        perform(get("/api/v1/bookings").param(parts[0], parts[1])), 400, "VALIDATION_FAILED");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"quantity\":1}",
        "{\"itemId\":\"../x\",\"quantity\":1}",
        "{\"itemId\":\"item-1\"}",
        "{\"itemId\":\"item-1\",\"quantity\":0}",
        "not json"
      })
  void rejectsBadBodies(String body) throws Exception {
    expectProblem(
        perform(
            MockMvcRequestBuilders.post("/api/v1/bookings")
                .header("Idempotency-Key", "k")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)),
        400,
        "VALIDATION_FAILED");
  }

  @Test
  void requiresAUsableIdempotencyKey() throws Exception {
    expectProblem(create(" ", "item-1", 1), 400, "IDEMPOTENCY_KEY_REQUIRED");
    expectProblem(create("k".repeat(101), "item-1", 1), 400, "VALIDATION_FAILED");
  }

  @Test
  void reportsUnknownPathsAndIds() throws Exception {
    expectProblem(perform(get("/api/v1/nothing")), 404, "NOT_FOUND");
    expectProblem(perform(get("/api/v1/bookings/not-a-uuid")), 400, "VALIDATION_FAILED");
    expectProblem(fetch(UUID.randomUUID()), 404, "NOT_FOUND");
  }

  @Test
  void requiresAValidToken() throws Exception {
    expectProblem(http.perform(get("/api/v1/bookings")), 401, "UNAUTHENTICATED")
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
    var unusable =
        new String[] {
          IDP.forgedTokenFor(user),
          IDP.tokenFor("u".repeat(101)),
          IDP.tokenFor(" "),
          IDP.token(claims -> {}) // no subject
        };
    for (var token : unusable) {
      expectProblem(
          http.perform(
              get("/api/v1/bookings").header(HttpHeaders.AUTHORIZATION, "Bearer " + token)),
          401,
          "UNAUTHENTICATED");
    }
  }

  @Test
  void documentsTheApi() throws Exception {
    http.perform(get("/v3/api-docs"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paths['/api/v1/bookings'].post").exists())
        .andExpect(jsonPath("$.paths['/api/v1/bookings/{id}/cancel'].post").exists());
  }

  private ResultActions expectProblem(ResultActions result, int status, String code)
      throws Exception {
    return result
        .andExpect(status().is(status))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value(code));
  }

  private ResultActions cancelIfMatch(String key, UUID id, String version) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/v1/bookings/{id}/cancel", id)
            .header("Idempotency-Key", key)
            .header(HttpHeaders.IF_MATCH, version));
  }

  private int statusOfCreate(String key) {
    try {
      return create(key, "item-1", 1).andReturn().getResponse().getStatus();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void setLease(String expression) {
    jdbc.update(
        "UPDATE idempotency_keys SET lease_expires_at = " + expression + " WHERE user_id = ?",
        user);
  }

  private UUID resourceIdOf(String key) {
    return jdbc.queryForObject(
        "SELECT resource_id FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
        UUID.class,
        user,
        key);
  }

  private int bookingCount() {
    return jdbc.queryForObject(
        "SELECT count(*) FROM bookings WHERE user_id = ?", Integer.class, user);
  }

  private java.util.List<String> historyOf(UUID id) {
    return jdbc.queryForList(
        "SELECT to_status FROM booking_history WHERE booking_id = ? ORDER BY booking_version",
        String.class,
        id);
  }
}
