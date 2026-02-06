package com.booking.orchestration.payment;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;

import com.booking.orchestration.payment.gateway.PaymentGateway;
import com.fasterxml.jackson.databind.ObjectMapper;

/** The whole service on a real Postgres, with the simulated gateway. */
@SpringBootTest
@AutoConfigureMockMvc
class PaymentApiIT {

  @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  static {
    POSTGRES.start();
  }

  @Autowired MockMvc http;
  @Autowired JdbcTemplate jdbc;
  @Autowired ObjectMapper json;

  @Autowired io.micrometer.core.instrument.MeterRegistry meters;

  @SpyBean PaymentGateway gateway;

  private ResultActions authorize(String key, UUID bookingId, String token) throws Exception {
    return http.perform(
        post("/api/v1/payments")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                "{\"bookingId\":\"%s\",\"userId\":\"u1\",\"amountMinor\":2500,\"currency\":\"USD\",\"paymentToken\":\"%s\"}"
                    .formatted(bookingId, token)));
  }

  private UUID authorized(UUID bookingId) throws Exception {
    var result =
        authorize(UUID.randomUUID().toString(), bookingId, "tok_ok")
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("AUTHORIZED"))
            // What may be shown of the card; the card number never reaches the service
            .andExpect(jsonPath("$.card.brand").value("visa"))
            .andExpect(jsonPath("$.card.last4").value("4242"))
            .andReturn();
    return UUID.fromString(
        json.readTree(result.getResponse().getContentAsString()).path("paymentId").asText());
  }

  private ResultActions step(UUID id, String action, String key) throws Exception {
    return http.perform(post("/api/v1/payments/{id}/" + action, id).header("Idempotency-Key", key));
  }

  @Test
  void authorizesThenCaptures() throws Exception {
    var id = authorized(UUID.randomUUID());

    step(id, "capture", "cap-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CAPTURED"))
        .andExpect(jsonPath("$.transactions", hasSize(2)))
        .andExpect(jsonPath("$.transactions[0].type").value("AUTHORIZE"))
        .andExpect(jsonPath("$.transactions[0].status").value("SUCCESS"))
        .andExpect(jsonPath("$.transactions[0].response.status").value("approved"))
        .andExpect(jsonPath("$.transactions[1].type").value("CAPTURE"))
        .andExpect(jsonPath("$.transactions[1].status").value("SUCCESS"));

    http.perform(get("/api/v1/payments/{id}", id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CAPTURED"));
  }

  private double operations(String operation, String outcome) {
    var counter =
        meters
            .find("payment.operations")
            .tag("operation", operation)
            .tag("outcome", outcome)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void countsEachGatewayOperationByItsOutcome() throws Exception {
    var approved = operations("authorize", "approved");
    var declined = operations("authorize", "declined");
    var captured = operations("capture", "approved");

    var id = authorized(UUID.randomUUID());
    step(id, "capture", "cap-m-" + id).andExpect(status().isOk());
    authorize(UUID.randomUUID().toString(), UUID.randomUUID(), "tok_decline");

    org.assertj.core.api.Assertions.assertThat(operations("authorize", "approved"))
        .isEqualTo(approved + 1);
    org.assertj.core.api.Assertions.assertThat(operations("authorize", "declined"))
        .isEqualTo(declined + 1);
    org.assertj.core.api.Assertions.assertThat(operations("capture", "approved"))
        .isEqualTo(captured + 1);
  }

  @Test
  void storesTheGatewayResponseAsJsonbWithoutTheToken() throws Exception {
    var id = authorized(UUID.randomUUID());

    var stored =
        jdbc.queryForMap(
            "SELECT request_payload::text AS req, response_payload ->> 'status' AS st"
                + " FROM payment_transactions WHERE payment_id = ? AND type = 'AUTHORIZE'",
            id);

    org.assertj.core.api.Assertions.assertThat(stored.get("st")).isEqualTo("approved");
    org.assertj.core.api.Assertions.assertThat((String) stored.get("req"))
        .contains("amountMinor")
        .doesNotContain("tok_ok");
  }

  @Test
  void repeatingARequestReplaysTheStoredResponse() throws Exception {
    var booking = UUID.randomUUID();
    var key = UUID.randomUUID().toString();
    var first = authorize(key, booking, "tok_ok").andExpect(status().isCreated()).andReturn();

    authorize(key, booking, "tok_ok")
        .andExpect(status().isCreated())
        .andExpect(header().string("Idempotent-Replay", "true"))
        .andExpect(
            header()
                .string(
                    "Location",
                    containsString(
                        json.readTree(first.getResponse().getContentAsString())
                            .path("paymentId")
                            .asText())));

    org.assertj.core.api.Assertions.assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payments WHERE booking_id = ?", Integer.class, booking))
        .isEqualTo(1);
  }

  @Test
  void rejectsAKeyReusedForAnotherRequest() throws Exception {
    var key = UUID.randomUUID().toString();
    authorize(key, UUID.randomUUID(), "tok_ok").andExpect(status().isCreated());

    authorize(key, UUID.randomUUID(), "tok_ok")
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISMATCH"));
  }

  @Test
  void requiresAnIdempotencyKey() throws Exception {
    http.perform(
            post("/api/v1/payments")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"bookingId\":\"%s\",\"userId\":\"u1\",\"amountMinor\":1,\"currency\":\"USD\",\"paymentToken\":\"t\"}"
                        .formatted(UUID.randomUUID())))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
  }

  @Test
  void validatesTheRequest() throws Exception {
    http.perform(
            post("/api/v1/payments")
                .header("Idempotency-Key", "k-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"bookingId\":\"%s\",\"userId\":\"u1\",\"amountMinor\":0,\"currency\":\"usd\",\"paymentToken\":\"\"}"
                        .formatted(UUID.randomUUID())))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void aDeclineIsDataAndLeavesTheBookingFreeToTryAgain() throws Exception {
    var booking = UUID.randomUUID();

    authorize(UUID.randomUUID().toString(), booking, "tok_decline")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("DECLINED"))
        .andExpect(jsonPath("$.transactions[0].status").value("FAILED"));

    authorize(UUID.randomUUID().toString(), booking, "tok_ok")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("AUTHORIZED"));

    http.perform(get("/api/v1/payments").param("bookingId", booking.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", hasSize(2)))
        .andExpect(jsonPath("$[0].status").value("AUTHORIZED"));
  }

  @Test
  void refusesASecondLiveAttemptForTheSameBooking() throws Exception {
    var booking = UUID.randomUUID();
    authorized(booking);

    authorize(UUID.randomUUID().toString(), booking, "tok_ok")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PAYMENT_IN_PROGRESS"));
  }

  @Test
  void refusesToPayABookingTwice() throws Exception {
    var booking = UUID.randomUUID();
    var id = authorized(booking);
    step(id, "capture", "cap-" + id).andExpect(status().isOk());

    authorize(UUID.randomUUID().toString(), booking, "tok_ok")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE"));
  }

  @Test
  void anUnansweredAuthorizationIsSettledByRepeatingTheRequest() throws Exception {
    var booking = UUID.randomUUID();
    var key = UUID.randomUUID().toString();

    var pending =
        authorize(key, booking, "tok_unknown")
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.status").value("AUTH_UNKNOWN"))
            .andReturn();
    var id = json.readTree(pending.getResponse().getContentAsString()).path("paymentId").asText();

    authorize(key, booking, "tok_unknown")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.paymentId").value(id))
        .andExpect(jsonPath("$.status").value("AUTHORIZED"))
        .andExpect(jsonPath("$.transactions", hasSize(1)))
        .andExpect(jsonPath("$.transactions[0].status").value("SUCCESS"));
  }

  @Test
  void capturingTwiceIsHarmless() throws Exception {
    var id = authorized(UUID.randomUUID());
    step(id, "capture", "cap-1-" + id).andExpect(status().isOk());

    step(id, "capture", "cap-2-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CAPTURED"))
        .andExpect(jsonPath("$.transactions", hasSize(2)));
  }

  @Test
  void aCaptureThatTimesOutIsFinishedByRepeatingIt() throws Exception {
    var id = authorized(UUID.randomUUID());
    when(gateway.capture(anyString(), anyString(), anyLong(), anyString()))
        .thenReturn(PaymentGateway.Result.unknown("timeout"))
        .thenCallRealMethod();

    step(id, "capture", "cap-" + id)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("CAPTURING"));

    step(id, "capture", "cap-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CAPTURED"));
  }

  @Test
  void aRefusedCaptureFailsThePayment() throws Exception {
    var id = authorized(UUID.randomUUID());
    when(gateway.capture(anyString(), anyString(), anyLong(), anyString()))
        .thenReturn(
            new PaymentGateway.Result(
                PaymentGateway.Outcome.DECLINED,
                null,
                Map.of("status", "declined", "pan", "4111111111111111")));

    step(id, "capture", "cap-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FAILED"))
        .andExpect(jsonPath("$.transactions[1].status").value("FAILED"))
        .andExpect(jsonPath("$.transactions[1].response.pan").doesNotExist());
  }

  @Test
  void aGatewayExceptionCountsAsNoAnswer() throws Exception {
    when(gateway.authorize(anyString(), any(), anyLong(), anyString()))
        .thenThrow(new IllegalStateException("connection reset"));

    authorize(UUID.randomUUID().toString(), UUID.randomUUID(), "tok_ok")
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("AUTH_UNKNOWN"));
  }

  @Test
  void voidsAnAuthorizationAndThenCannotCaptureIt() throws Exception {
    var id = authorized(UUID.randomUUID());

    step(id, "void", "void-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VOIDED"))
        .andExpect(jsonPath("$.transactions[1].type").value("VOID"));

    step(id, "capture", "cap-" + id)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE"));
  }

  @Test
  void cannotVoidAfterCapture() throws Exception {
    var id = authorized(UUID.randomUUID());
    step(id, "capture", "cap-" + id).andExpect(status().isOk());

    step(id, "void", "void-" + id).andExpect(status().isConflict());
  }

  @Test
  void answersNotFoundForUnknownPayments() throws Exception {
    http.perform(get("/api/v1/payments/{id}", UUID.randomUUID()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    step(UUID.randomUUID(), "capture", "k-" + UUID.randomUUID()).andExpect(status().isNotFound());
  }

  @Test
  void answersMalformedAndMistypedRequestsWithProblems() throws Exception {
    http.perform(
            post("/api/v1/payments")
                .header("Idempotency-Key", "k-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    http.perform(get("/api/v1/payments/not-a-uuid"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    http.perform(get("/api/v1/payments"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    http.perform(get("/api/v1/nothing-here"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("NOT_FOUND"));
  }

  @Test
  void rejectsAnOverlongIdempotencyKey() throws Exception {
    authorize("k".repeat(101), UUID.randomUUID(), "tok_ok")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void voidingTwiceIsHarmless() throws Exception {
    var id = authorized(UUID.randomUUID());
    step(id, "void", "void-1-" + id).andExpect(status().isOk());

    step(id, "void", "void-2-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VOIDED"));
    step(id, "void", "void-1-" + id)
        .andExpect(status().isOk())
        .andExpect(header().string("Idempotent-Replay", "true"));
    step(UUID.randomUUID(), "void", "void-" + UUID.randomUUID()).andExpect(status().isNotFound());
  }

  @Test
  void aVoidTheGatewayDoesNotConfirmIsFinishedByRepeatingIt() throws Exception {
    var id = authorized(UUID.randomUUID());
    when(gateway.voidAuthorization(anyString(), anyString()))
        .thenReturn(PaymentGateway.Result.unknown("timeout"))
        .thenCallRealMethod();

    step(id, "void", "void-" + id)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("AUTHORIZED"));
    step(id, "void", "void-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VOIDED"));
  }

  @Test
  void aCaptureOfAnUnauthorizedPaymentIsRefused() throws Exception {
    var booking = UUID.randomUUID();
    var declined = authorize(UUID.randomUUID().toString(), booking, "tok_decline").andReturn();
    var id =
        UUID.fromString(
            json.readTree(declined.getResponse().getContentAsString()).path("paymentId").asText());

    step(id, "capture", "cap-" + id)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE"));
    step(id, "void", "void-" + id).andExpect(status().isConflict());
  }

  @Test
  void replaysAStoredRefusal() throws Exception {
    var declined =
        authorize(UUID.randomUUID().toString(), UUID.randomUUID(), "tok_decline").andReturn();
    var id =
        UUID.fromString(
            json.readTree(declined.getResponse().getContentAsString()).path("paymentId").asText());
    step(id, "capture", "same-" + id).andExpect(status().isConflict());

    step(id, "capture", "same-" + id)
        .andExpect(status().isConflict())
        .andExpect(header().string("Idempotent-Replay", "true"));
  }

  @Test
  void refundsACapturedPayment() throws Exception {
    var id = authorized(UUID.randomUUID());
    step(id, "capture", "cap-" + id).andExpect(status().isOk());

    step(id, "refund", "ref-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REFUNDED"))
        .andExpect(jsonPath("$.transactions[2].type").value("REFUND"))
        .andExpect(jsonPath("$.transactions[2].status").value("SUCCESS"));
    // Again, under the same key and under another one
    step(id, "refund", "ref-" + id)
        .andExpect(status().isOk())
        .andExpect(header().string("Idempotent-Replay", "true"));
    step(id, "refund", "ref-2-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REFUNDED"));
  }

  @Test
  void aRefundTheGatewayDoesNotConfirmIsFinishedByRepeatingIt() throws Exception {
    var id = authorized(UUID.randomUUID());
    step(id, "capture", "cap-" + id).andExpect(status().isOk());
    when(gateway.refund(anyString(), anyString(), anyLong(), anyString()))
        .thenReturn(PaymentGateway.Result.unknown("timeout"))
        .thenCallRealMethod();

    step(id, "refund", "ref-" + id)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.status").value("CAPTURED"));
    step(id, "refund", "ref-" + id)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REFUNDED"));
  }

  @Test
  void onlyACapturedPaymentCanBeRefunded() throws Exception {
    var id = authorized(UUID.randomUUID());

    step(id, "refund", "ref-" + id)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE"));
    step(UUID.randomUUID(), "refund", "ref-x").andExpect(status().isNotFound());
  }

  @Test
  void acceptsOnlySignedWebhooks() throws Exception {
    var t = String.valueOf(java.time.Instant.now().getEpochSecond());
    var body = "{\"type\":\"payment.captured\"}";
    when(gateway.verifyWebhook(anyString(), anyString())).thenReturn(true);
    http.perform(
            post("/api/v1/payments/webhooks/gateway")
                .header("Gateway-Signature", "t=" + t + ",v1=ok")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isOk());

    when(gateway.verifyWebhook(anyString(), any())).thenCallRealMethod();
    http.perform(
            post("/api/v1/payments/webhooks/gateway")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isUnauthorized());
  }
}
