package com.booking.orchestration.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.ObjectMapper;

class InventoryApiIT extends IntegrationTestBase {

  @Autowired private MockMvc http;
  @Autowired private ObjectMapper json;

  private final UUID booking = UUID.randomUUID();

  @Test
  void showsAvailability() throws Exception {
    createItem(10);
    reserve(booking, 3).andExpect(status().isOk());

    fetch(IDP.tokenFor("alice"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.itemId").value(item))
        .andExpect(jsonPath("$.available").value(7))
        .andExpect(jsonPath("$.price.amountMinor").value(250))
        .andExpect(jsonPath("$.price.currency").value("USD"))
        .andExpect(jsonPath("$.eventDate").value("2026-06-01T18:00:00Z"));
  }

  @Test
  void requiresAValidTokenForAvailability() throws Exception {
    expectProblem(http.perform(get(path())), 401, "UNAUTHENTICATED")
        .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
    expectProblem(fetch(IDP.forgedTokenFor("alice")), 401, "UNAUTHENTICATED");
  }

  @Test
  void reservesOncePerBooking() throws Exception {
    createItem(10);
    var before = Instant.now();

    var first =
        reserve(booking, 2)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.unitPrice.amountMinor").value(250))
            .andExpect(jsonPath("$.unitPrice.currency").value("USD"));
    var repeated = reserve(booking, 2).andExpect(status().isOk());

    assertThat(expiryIn(repeated)).isEqualTo(expiryIn(first));
    assertThat(expiryIn(first))
        .isBetween(before.plus(Duration.ofMinutes(9)), before.plus(Duration.ofMinutes(11)));
    assertCounters(10, 2, 0);
  }

  @Test
  void refusesMoreThanIsAvailable() throws Exception {
    createItem(3);
    reserve(booking, 2).andExpect(status().isOk());

    expectProblem(reserve(UUID.randomUUID(), 2), 409, "SOLD_OUT")
        .andExpect(jsonPath("$.detail", containsString("1 available")));
    expectProblem(reserve(UUID.randomUUID(), Integer.MAX_VALUE), 409, "SOLD_OUT");
    assertCounters(3, 2, 0);
  }

  @Test
  void refusesADifferentReservationForTheSameBooking() throws Exception {
    createItem(10);
    reserve(booking, 2).andExpect(status().isOk());

    expectProblem(reserve(booking, 3), 409, "INVALID_STATE");
    assertCounters(10, 2, 0);
  }

  @Test
  void confirmsOnce() throws Exception {
    createItem(10);
    reserve(booking, 2).andExpect(status().isOk());

    confirm(booking).andExpect(status().isNoContent());
    confirm(booking).andExpect(status().isNoContent());

    assertThat(statusOf(booking)).isEqualTo("CONFIRMED");
    assertCounters(10, 0, 2);
  }

  @Test
  void doesNotReleaseSoldUnits() throws Exception {
    createItem(10);
    reserve(booking, 2).andExpect(status().isOk());
    confirm(booking).andExpect(status().isNoContent());

    expectProblem(release(booking, "COMPENSATION"), 409, "INVALID_STATE");
    assertCounters(10, 0, 2);
  }

  @ParameterizedTest
  @CsvSource({"USER_CANCELLED, RELEASED", "COMPENSATION, RELEASED", "EXPIRY, EXPIRED"})
  void releasesOnceAndForGood(String reason, String outcome) throws Exception {
    createItem(10);
    reserve(booking, 2).andExpect(status().isOk());

    release(booking, reason).andExpect(status().isNoContent());
    release(booking, "COMPENSATION").andExpect(status().isNoContent());

    assertThat(statusOf(booking)).isEqualTo(outcome);
    assertCounters(10, 0, 0);
    expectProblem(confirm(booking), 409, "INVALID_STATE");
    expectProblem(reserve(booking, 2), 409, "INVALID_STATE");
    assertCounters(10, 0, 0);
  }

  @Test
  void toleratesReleasingNothingButNotConfirmingNothing() throws Exception {
    createItem(10);

    release(booking, "EXPIRY").andExpect(status().isNoContent());
    expectProblem(confirm(booking), 404, "NOT_FOUND");
  }

  @Test
  void onlyTouchesReservationsOfTheItemInThePath() throws Exception {
    createItem(10);
    reserve(booking, 2).andExpect(status().isOk());
    var body = "{\"bookingId\":\"" + booking + "\",\"reason\":\"EXPIRY\"}";

    expectProblem(send("/api/v1/inventory/other/confirm", body), 404, "NOT_FOUND");
    send("/api/v1/inventory/other/release", body).andExpect(status().isNoContent());

    assertThat(statusOf(booking)).isEqualTo("RESERVED");
    assertCounters(10, 2, 0);
  }

  @Test
  void reportsUnknownItems() throws Exception {
    expectProblem(fetch(IDP.tokenFor("alice")), 404, "NOT_FOUND");
    expectProblem(reserve(booking, 1), 404, "NOT_FOUND");
    expectProblem(changeCapacity(IDP.tokenFor("root", "ADMIN"), "5"), 404, "NOT_FOUND");
  }

  @Test
  void reportsUnknownPaths() throws Exception {
    var token = "Bearer " + IDP.tokenFor("alice");

    expectProblem(
        http.perform(get("/api/v1/nope").header(HttpHeaders.AUTHORIZATION, token)),
        404,
        "NOT_FOUND");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"quantity\":1}",
        "{\"bookingId\":\"00000000-0000-0000-0000-000000000001\",\"quantity\":0}",
        "{\"bookingId\":\"00000000-0000-0000-0000-000000000001\"}",
        "{\"bookingId\":\"nope\",\"quantity\":1}",
        "{"
      })
  void refusesInvalidReservations(String body) throws Exception {
    expectProblem(send(path() + "/reserve", body), 400, "VALIDATION_FAILED");
  }

  @Test
  void letsAdminsChangeTheCapacity() throws Exception {
    var admin = IDP.tokenFor("root", "ADMIN");
    createItem(10);
    reserve(booking, 4).andExpect(status().isOk());

    changeCapacity(admin, "4")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalCapacity").value(4))
        .andExpect(jsonPath("$.reserved").value(4))
        .andExpect(jsonPath("$.sold").value(0))
        .andExpect(jsonPath("$.available").value(0));
    expectProblem(changeCapacity(admin, "3"), 409, "INVALID_STATE");
    expectProblem(changeCapacity(admin, "-1"), 400, "VALIDATION_FAILED");
    expectProblem(changeCapacity(admin, "null"), 400, "VALIDATION_FAILED");
    assertCounters(4, 4, 0);
  }

  @Test
  void letsOnlyAdminsChangeTheCapacity() throws Exception {
    createItem(10);

    expectProblem(changeCapacity(IDP.tokenFor("alice", "USER"), "5"), 403, "FORBIDDEN");
    expectProblem(changeCapacity(IDP.forgedTokenFor("root", "ADMIN"), "5"), 401, "UNAUTHENTICATED");
    assertCounters(10, 0, 0);
  }

  private String path() {
    return "/api/v1/inventory/" + item;
  }

  private ResultActions fetch(String token) throws Exception {
    return http.perform(get(path()).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
  }

  private ResultActions reserve(UUID bookingId, int quantity) throws Exception {
    return send(
        path() + "/reserve", "{\"bookingId\":\"" + bookingId + "\",\"quantity\":" + quantity + "}");
  }

  private ResultActions confirm(UUID bookingId) throws Exception {
    return send(path() + "/confirm", "{\"bookingId\":\"" + bookingId + "\"}");
  }

  private ResultActions release(UUID bookingId, String reason) throws Exception {
    return send(
        path() + "/release", "{\"bookingId\":\"" + bookingId + "\",\"reason\":\"" + reason + "\"}");
  }

  private ResultActions send(String path, String body) throws Exception {
    return http.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private ResultActions changeCapacity(String token, String capacity) throws Exception {
    return http.perform(
        put("/api/v1/admin/inventory/{itemId}/capacity", item)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"totalCapacity\":" + capacity + "}"));
  }

  private Instant expiryIn(ResultActions response) throws Exception {
    var body = response.andReturn().getResponse().getContentAsString();
    return Instant.parse(json.readTree(body).path("expiresAt").asText());
  }

  private static ResultActions expectProblem(ResultActions response, int status, String code)
      throws Exception {
    return response
        .andExpect(status().is(status))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.code").value(code))
        .andExpect(jsonPath("$.status").value(status));
  }
}
