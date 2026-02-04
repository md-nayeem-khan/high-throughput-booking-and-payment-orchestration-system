package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.github.tomakehurst.wiremock.client.WireMock;

/** What USER, PARTNER, SUPPORT and ADMIN may do with bookings. */
class BookingRolesIT extends IntegrationTestBase {

  private final String partner = "partner-" + UUID.randomUUID();
  private final String support = "support-" + UUID.randomUUID();
  private final String admin = "admin-" + UUID.randomUUID();

  @Test
  void partnerBooksForAUserAndSeesWhatItMade() throws Exception {
    var created =
        as(partner, "PARTNER", createFor(user, "p1"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.userId").value(user))
            .andExpect(jsonPath("$.bookedBy").value(partner));
    var id = body(created).path("bookingId").asText();

    // The user owns it like any other booking
    perform(get("/api/v1/bookings/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.bookedBy").value(partner));
    as(partner, "PARTNER", get("/api/v1/bookings/{id}", id)).andExpect(status().isOk());
    as(partner, "PARTNER", get("/api/v1/bookings"))
        .andExpect(jsonPath("$.items[0].bookingId").value(id))
        .andExpect(jsonPath("$.items.length()").value(1));

    // Other partners do not see it
    var other = "partner-" + UUID.randomUUID();
    expectProblem(as(other, "PARTNER", get("/api/v1/bookings/{id}", id)), 404, "NOT_FOUND");
    as(other, "PARTNER", get("/api/v1/bookings")).andExpect(jsonPath("$.items.length()").value(0));

    // The partner may cancel it
    as(partner, "PARTNER", post("/api/v1/bookings/{id}/cancel", id).header("Idempotency-Key", "c"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  @Test
  void partnerKeysDoNotMixWithTheUsersOwn() throws Exception {
    var byPartner = body(as(partner, "PARTNER", createFor(user, "same-key")));
    var byUser = body(create("same-key", "item-2", 1));

    assertThat(byUser.path("bookingId").asText())
        .isNotEqualTo(byPartner.path("bookingId").asText());
  }

  @Test
  void pagesThroughThePartnersBookings() throws Exception {
    as(partner, "PARTNER", createFor("user-a-" + user, "a")).andExpect(status().isCreated());
    as(partner, "PARTNER", createFor("user-b-" + user, "b")).andExpect(status().isCreated());

    var page = body(as(partner, "PARTNER", get("/api/v1/bookings").param("limit", "1")));
    assertThat(page.path("items").get(0).path("userId").asText()).startsWith("user-b-");
    var next =
        body(
            as(
                partner,
                "PARTNER",
                get("/api/v1/bookings")
                    .param("limit", "1")
                    .param("cursor", page.path("nextCursor").asText())));
    assertThat(next.path("items").get(0).path("userId").asText()).startsWith("user-a-");
  }

  @Test
  void onlyPartnersBookForOthersAndTheyMustSayForWhom() throws Exception {
    expectProblem(as(user, "USER", createFor("someone-else", "k")), 403, "FORBIDDEN");
    expectProblem(
        as(partner, "PARTNER", createWith("{\"itemId\":\"i\",\"quantity\":1}", "k")),
        400,
        "VALIDATION_FAILED");
  }

  @Test
  void staffSeeEveryBookingAndListTheUserTheyName() throws Exception {
    var id = book("item-1");

    for (var role : new String[] {"SUPPORT", "ADMIN"}) {
      as(support, role, get("/api/v1/bookings/{id}", id)).andExpect(status().isOk());
      as(support, role, get("/api/v1/bookings").param("userId", user))
          .andExpect(jsonPath("$.items[0].bookingId").value(id.toString()));
      expectProblem(as(support, role, get("/api/v1/bookings")), 400, "VALIDATION_FAILED");
    }
  }

  @Test
  void usersListOnlyTheirOwnBookings() throws Exception {
    book("item-1");

    perform(get("/api/v1/bookings").param("userId", user)).andExpect(status().isOk());
    expectProblem(
        as("someone-" + user, "USER", get("/api/v1/bookings").param("userId", user)),
        403,
        "FORBIDDEN");
  }

  @Test
  void supportNeitherBooksNorCancels() throws Exception {
    var id = book("item-1");

    expectProblem(as(support, "SUPPORT", createFor(null, "k")), 403, "FORBIDDEN");
    expectProblem(
        as(
            support,
            "SUPPORT",
            post("/api/v1/bookings/{id}/cancel", id).header("Idempotency-Key", "c")),
        403,
        "FORBIDDEN");
  }

  @Test
  void adminCancelsAnyUnpaidBooking() throws Exception {
    var id = book("item-1");

    as(admin, "ADMIN", post("/api/v1/bookings/{id}/cancel", id).header("Idempotency-Key", "c"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  @Test
  void tokensWithoutARoleAreRefused() throws Exception {
    expectProblem(
        http.perform(
            get("/api/v1/bookings")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor(user, new String[0]))),
        403,
        "FORBIDDEN");
  }

  @Test
  void supportRefundsAPaidBookingOnce() throws Exception {
    var id = paidBooking();
    var paymentId = UUID.randomUUID();
    stubPayments(id, "[{\"paymentId\":\"" + paymentId + "\",\"status\":\"CAPTURED\"}]");
    PAYMENT.stubFor(
        WireMock.post(urlPathEqualTo("/api/v1/payments/" + paymentId + "/refund"))
            .willReturn(okJson("{\"paymentId\":\"" + paymentId + "\",\"status\":\"REFUNDED\"}")));

    as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.statusReason").value("REFUNDED"))
        .andExpect(jsonPath("$.paymentStatus").value("REFUNDED"));
    as(admin, "ADMIN", post("/api/v1/bookings/{id}/refund", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.statusReason").value("REFUNDED"));

    PAYMENT.verify(
        1,
        postRequestedFor(urlPathEqualTo("/api/v1/payments/" + paymentId + "/refund"))
            .withHeader("Idempotency-Key", equalTo("booking-refund-" + id)));
    // The user sees the outcome too
    perform(get("/api/v1/bookings/{id}", id))
        .andExpect(jsonPath("$.paymentStatus").value("REFUNDED"));
  }

  @Test
  void aRefundTheGatewayHasNotConfirmedIsReportedAsPending() throws Exception {
    var id = paidBooking();
    var paymentId = UUID.randomUUID();
    stubPayments(id, "[{\"paymentId\":\"" + paymentId + "\",\"status\":\"CAPTURED\"}]");
    PAYMENT.stubFor(
        WireMock.post(urlPathEqualTo("/api/v1/payments/" + paymentId + "/refund"))
            .willReturn(
                aResponse()
                    .withStatus(202)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"paymentId\":\"" + paymentId + "\",\"status\":\"CAPTURED\"}")));

    as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", id))
        .andExpect(status().isAccepted())
        .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
        .andExpect(jsonPath("$.status").value("CONFIRMED"));
  }

  @Test
  void aPaymentAlreadyRefundedEndsTheBooking() throws Exception {
    var id = paidBooking();
    stubPayments(id, "[{\"paymentId\":\"" + UUID.randomUUID() + "\",\"status\":\"REFUNDED\"}]");

    as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.statusReason").value("REFUNDED"));
  }

  @Test
  void refusesRefundsThatCannotBeMade() throws Exception {
    var unpaid = book("item-1");
    expectProblem(
        as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", unpaid)), 409, "INVALID_STATE");
    expectProblem(
        as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", UUID.randomUUID())),
        404,
        "NOT_FOUND");

    var paid = paidBooking();
    expectProblem(perform(post("/api/v1/bookings/{id}/refund", paid)), 403, "FORBIDDEN");
    expectProblem(
        as(partner, "PARTNER", post("/api/v1/bookings/{id}/refund", paid)), 403, "FORBIDDEN");

    stubPayments(paid, "[{\"paymentId\":\"" + UUID.randomUUID() + "\",\"status\":\"VOIDED\"}]");
    expectProblem(
        as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", paid)), 409, "INVALID_STATE");

    PAYMENT.resetAll();
    PAYMENT.stubFor(
        WireMock.get(urlPathEqualTo("/api/v1/payments")).willReturn(aResponse().withStatus(500)));
    expectProblem(
        as(support, "SUPPORT", post("/api/v1/bookings/{id}/refund", paid)),
        503,
        "SERVICE_UNAVAILABLE");
  }

  private UUID paidBooking() throws Exception {
    var id = book("item-" + UUID.randomUUID());
    jdbc.update("UPDATE bookings SET status = 'CONFIRMED' WHERE id = ?", id);
    return id;
  }

  private static void stubPayments(UUID bookingId, String body) {
    PAYMENT.stubFor(
        WireMock.get(urlPathEqualTo("/api/v1/payments"))
            .withQueryParam("bookingId", equalTo(bookingId.toString()))
            .willReturn(okJson(body)));
  }

  private MockHttpServletRequestBuilder createFor(String userId, String key) {
    var forWhom = userId == null ? "" : ",\"userId\":\"" + userId + "\"";
    return createWith(
        "{\"itemId\":\"item-" + UUID.randomUUID() + "\",\"quantity\":1" + forWhom + "}", key);
  }

  private static MockHttpServletRequestBuilder createWith(String body, String key) {
    return post("/api/v1/bookings")
        .header("Idempotency-Key", key)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body);
  }

  private ResultActions as(String subject, String role, MockHttpServletRequestBuilder request)
      throws Exception {
    return http.perform(
        request.header(HttpHeaders.AUTHORIZATION, "Bearer " + IDP.tokenFor(subject, role)));
  }

  private static ResultActions expectProblem(ResultActions result, int status, String code)
      throws Exception {
    return result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
  }
}
