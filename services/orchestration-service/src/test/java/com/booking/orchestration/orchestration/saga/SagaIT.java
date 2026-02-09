package com.booking.orchestration.orchestration.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import com.booking.orchestration.common.events.EventOutboxRelay;
import com.booking.orchestration.orchestration.client.BookingClient;
import com.booking.orchestration.orchestration.client.InventoryClient;
import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.ParticipantUnavailableException;
import com.booking.orchestration.orchestration.client.PaymentClient;
import com.booking.orchestration.orchestration.client.PaymentClient.CapturedPayment;
import com.booking.orchestration.orchestration.client.PaymentClient.Payment;
import com.booking.orchestration.orchestration.client.PaymentClient.Position;
import com.booking.orchestration.orchestration.domain.SagaStatus;

/** The saga against a real Postgres, with the three participants replaced. */
@SpringBootTest
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
@AutoConfigureObservability(tracing = false)
@TestPropertySource(
    properties = {
      "saga.initial-backoff=1ms",
      "saga.backoff-multiplier=1",
      "saga.max-forward-attempts=3",
      "saga.recovery-interval-ms=3600000",
      // Personal data and payment tokens are encrypted at rest
      "platform.encryption.keys.it=ZmllbGQtZW5jcnlwdGlvbi10ZXN0LWtleS0zMi1ieXQ="
    })
class SagaIT {

  @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  static {
    POSTGRES.start();
  }

  @MockBean PaymentClient payments;
  @MockBean InventoryClient inventory;
  @MockBean BookingClient bookings;
  // Sending is the relay's business and has its own tests; here the outbox is only read
  @MockBean EventOutboxRelay relay;

  @Autowired SagaCoordinator coordinator;
  @Autowired SagaRecovery recovery;
  @Autowired SagaMetrics sagaMetrics;
  @Autowired io.micrometer.core.instrument.MeterRegistry meters;
  @Autowired JdbcTemplate jdbc;
  @Autowired CompensationGuard guard;
  @Autowired JobCursors cursors;
  @Autowired PaymentReconciliation reconciliation;
  @Autowired org.springframework.test.web.servlet.MockMvc http;

  private final UUID paymentId = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    reset(payments, inventory, bookings);
    when(payments.authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(new Payment(paymentId, "AUTHORIZED"));
    when(payments.capture(anyString(), eq(paymentId)))
        .thenReturn(new Payment(paymentId, "CAPTURED"));
    when(payments.voidAuthorization(anyString(), eq(paymentId)))
        .thenReturn(new Payment(paymentId, "VOIDED"));
  }

  private UUID start(UUID bookingId) {
    return coordinator
        .start(
            new StartSaga(
                bookingId, "u1", "item-1", 2, 25_800, "USD", "tok_visa", "u1@example.com", null))
        .getId();
  }

  private SagaStatus statusOf(UUID sagaId) {
    return coordinator.find(sagaId).orElseThrow().getStatus();
  }

  private void makeDue(UUID sagaId) {
    jdbc.update(
        "UPDATE saga_instances SET next_action_at = now() - interval '1 second' WHERE id = ?",
        sagaId);
  }

  private int outbox(String eventType) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM outbox WHERE payload ->> 'notificationType' = ?",
        Integer.class,
        eventType);
  }

  @Test
  void aPaidBookingRunsAllFiveSteps() {
    var bookingId = UUID.randomUUID();
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);

    var saga = coordinator.find(sagaId).orElseThrow();
    assertThat(saga.getStatus()).isEqualTo(SagaStatus.COMPLETED);
    assertThat(saga.getPaymentId()).isEqualTo(paymentId);
    assertThat(saga.getCompletedAt()).isNotNull();
    assertThat(saga.getPayload()).doesNotContainKey("paymentToken");
    assertThat(coordinator.stepsOf(sagaId))
        .extracting(s -> s.getStepName() + ":" + s.getStatus())
        .containsExactly(
            "AUTHORIZE_PAYMENT:COMPLETED",
            "CONFIRM_INVENTORY:COMPLETED",
            "CONFIRM_BOOKING:COMPLETED",
            "CAPTURE_PAYMENT:COMPLETED",
            "SEND_NOTIFICATION:COMPLETED");
    assertThat(outbox("BookingConfirmed")).isGreaterThanOrEqualTo(1);
    verify(inventory).confirm("item-1", bookingId);
    verify(bookings).confirm(bookingId);
  }

  @Test
  void aDeclinedCardEndsTheAttemptAndKeepsTheHold() {
    when(payments.authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(new Payment(paymentId, "DECLINED"));
    var sagaId = start(UUID.randomUUID());

    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.AUTH_FAILED);
    verify(inventory, never()).confirm(anyString(), any());
    verify(inventory, never()).release(anyString(), any());
    assertThat(outbox("PaymentFailed")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void aLostHoldCompensatesWithVoidReleaseAndExpiry() {
    var bookingId = UUID.randomUUID();
    org.mockito.Mockito.doThrow(new ParticipantRejectedException(409, "hold released", null))
        .when(inventory)
        .confirm("item-1", bookingId);
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.COMPENSATED);
    verify(payments).voidAuthorization(anyString(), eq(paymentId));
    verify(inventory).release("item-1", bookingId);
    verify(bookings).expire(bookingId);
    verify(bookings, never()).confirm(any());
    verify(payments, never()).capture(anyString(), any());
    assertThat(coordinator.stepsOf(sagaId))
        .extracting(s -> s.getStepName() + ":" + s.getStatus())
        .contains(
            "VOID_PAYMENT:COMPENSATED",
            "RELEASE_INVENTORY:COMPENSATED",
            "EXPIRE_BOOKING:COMPENSATED");
    assertThat(outbox("BookingCancelled")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void aFailedCompensationWaitsAndResumesWithoutRepeatingTheOnesDone() {
    var bookingId = UUID.randomUUID();
    org.mockito.Mockito.doThrow(new ParticipantRejectedException(409, "hold released", null))
        .when(inventory)
        .confirm("item-1", bookingId);
    org.mockito.Mockito.doThrow(new ParticipantUnavailableException("down", null))
        .doNothing()
        .when(inventory)
        .release("item-1", bookingId);
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);
    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.COMPENSATING);

    makeDue(sagaId);
    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.COMPENSATED);
    verify(payments, times(1)).voidAuthorization(anyString(), eq(paymentId)); // not repeated
    verify(inventory, times(2)).release("item-1", bookingId);
  }

  @Test
  void aWaitingSagaIsLeftAloneUntilItIsDue() {
    when(payments.capture(anyString(), eq(paymentId)))
        .thenThrow(new ParticipantUnavailableException("gateway down", null))
        .thenReturn(new Payment(paymentId, "CAPTURED"));
    var bookingId = UUID.randomUUID();
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);
    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.CAPTURING);
    assertThat(coordinator.find(sagaId).orElseThrow().getStepAttempts()).isEqualTo(1);

    makeDue(sagaId);
    jdbc.update(
        "UPDATE saga_instances SET next_action_at = now() + interval '1 hour' WHERE id = ?",
        sagaId);
    coordinator.drive(sagaId); // not due: no call
    verify(payments, times(1)).capture(anyString(), eq(paymentId));
  }

  @Test
  void recoveryResumesASagaLeftBehindWithoutRepeatingFinishedSteps() {
    when(payments.capture(anyString(), eq(paymentId)))
        .thenThrow(new ParticipantUnavailableException("gateway down", null))
        .thenReturn(new Payment(paymentId, "CAPTURED"));
    var bookingId = UUID.randomUUID();
    var sagaId = start(bookingId);
    coordinator.drive(sagaId);
    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.CAPTURING);

    // "The pod died": the lease ran out
    makeDue(sagaId);
    var recovered = recovery.sweep();

    assertThat(recovered).isGreaterThanOrEqualTo(1);
    await().atMost(Duration.ofSeconds(10)).until(() -> statusOf(sagaId) == SagaStatus.COMPLETED);
    verify(inventory, times(1)).confirm("item-1", bookingId);
    verify(bookings, times(1)).confirm(bookingId);
    verify(payments, times(2)).capture(anyString(), eq(paymentId));
  }

  private double finished(String outcome) {
    var counter = meters.find("saga.finished").tag("outcome", outcome).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void countsFinishedSagasAndHowLongTheyTook() {
    var before = finished("completed");

    coordinator.drive(start(UUID.randomUUID()));

    assertThat(finished("completed")).isEqualTo(before + 1);
    assertThat(meters.get("saga.duration").tag("outcome", "completed").timer().count())
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  void countsTheSagasThatWaitForAPerson() {
    var before = finished("manual_review");
    when(payments.capture(anyString(), eq(paymentId)))
        .thenThrow(new ParticipantUnavailableException("gateway down", null));
    var sagaId = start(UUID.randomUUID());
    for (var i = 0; i < 5; i++) {
      makeDue(sagaId);
      coordinator.drive(sagaId);
    }

    sagaMetrics.refresh();

    assertThat(finished("manual_review")).isEqualTo(before + 1);
    assertThat(meters.get("saga.manual.review").gauge().value()).isGreaterThanOrEqualTo(1);
    assertThat(meters.get("saga.in.progress").gauge().value()).isGreaterThanOrEqualTo(0);
  }

  @Test
  void aStepThatNeverSucceedsAfterThePivotAsksAPerson() {
    when(payments.capture(anyString(), eq(paymentId)))
        .thenThrow(new ParticipantUnavailableException("gateway down", null));
    var sagaId = start(UUID.randomUUID());

    for (var i = 0; i < 5; i++) {
      makeDue(sagaId);
      coordinator.drive(sagaId);
    }

    var saga = coordinator.find(sagaId).orElseThrow();
    assertThat(saga.getStatus()).isEqualTo(SagaStatus.MANUAL_REVIEW);
    assertThat(saga.getFailureReason()).contains("gave up");
    verify(payments, times(3)).capture(anyString(), eq(paymentId));
    assertThat(coordinator.due(100)).doesNotContain(sagaId);
  }

  @Test
  void aBookingHasOneActiveSaga() {
    var bookingId = UUID.randomUUID();

    var first = start(bookingId);
    var second = start(bookingId);

    assertThat(second).isEqualTo(first);
  }

  @Test
  void keepsPersonalDataAndTheTokenEncryptedAtRest() {
    var bookingId = UUID.randomUUID();
    start(bookingId);

    var stored =
        jdbc.queryForMap(
            "SELECT payload ->> 'email' AS email, payload ->> 'paymentToken' AS token"
                + " FROM saga_instances WHERE booking_id = ?",
            bookingId);
    assertThat(stored.get("email").toString()).startsWith("enc:it:").doesNotContain("u1@");
    assertThat(stored.get("token").toString()).startsWith("enc:it:").doesNotContain("tok_visa");
  }

  @Test
  void theNotificationIsAppendedToTheOutboxForTheNotificationTopic() {
    var bookingId = UUID.randomUUID();
    coordinator.drive(start(bookingId));

    var rows =
        jdbc.queryForList(
            "SELECT topic, event_type, payload ->> 'email' AS email FROM outbox WHERE aggregate_id = ?",
            bookingId.toString());
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0))
        .containsEntry("topic", "notification-requests")
        .containsEntry("event_type", "com.booking.orchestration.events.NotificationRequested");
    assertThat(rows.get(0).get("email").toString()).contains("u1@example.com");
  }

  @Test
  void anAuthorizationTheGatewayNeverDecidesIsVoidedWhenThePaymentIsKnown() {
    when(payments.authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(new Payment(paymentId, "AUTH_UNKNOWN"));
    var sagaId = start(UUID.randomUUID());

    for (var i = 0; i < 4; i++) {
      makeDue(sagaId);
      coordinator.drive(sagaId);
    }

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.COMPENSATED);
    verify(payments).voidAuthorization(anyString(), eq(paymentId));
    verify(inventory, never()).confirm(anyString(), any());
  }

  @Test
  void anAuthorizationThatNeverAnswersAndNamesNoPaymentEndsTheAttempt() {
    when(payments.authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString()))
        .thenThrow(new ParticipantUnavailableException("down", null));
    var sagaId = start(UUID.randomUUID());

    for (var i = 0; i < 4; i++) {
      makeDue(sagaId);
      coordinator.drive(sagaId);
    }

    var saga = coordinator.find(sagaId).orElseThrow();
    assertThat(saga.getStatus()).isEqualTo(SagaStatus.AUTH_FAILED);
    assertThat(saga.getPayload()).doesNotContainKey("paymentToken");
    verify(payments, times(3))
        .authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString());
  }

  @Test
  void aRefusedAuthorizationEndsTheAttempt() {
    when(payments.authorize(anyString(), any(), anyString(), anyLong(), anyString(), anyString()))
        .thenThrow(new ParticipantRejectedException(409, "already paid", null));
    var sagaId = start(UUID.randomUUID());

    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.AUTH_FAILED);
    assertThat(coordinator.find(sagaId).orElseThrow().getFailureReason()).contains("already paid");
  }

  @Test
  void afterThePivotARefusalAsksAPersonInsteadOfUndoingIt() {
    var bookingId = UUID.randomUUID();
    org.mockito.Mockito.doThrow(new ParticipantRejectedException(409, "not pending", null))
        .when(bookings)
        .confirm(bookingId);
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.MANUAL_REVIEW);
    verify(inventory, never()).release(anyString(), any());
    verify(payments, never()).capture(anyString(), any());
  }

  @Test
  void aPersonCanUndoAPaidSagaWhichRefundsIt() {
    when(payments.refund(anyString(), eq(paymentId)))
        .thenReturn(new Payment(paymentId, "REFUNDED"));
    var bookingId = UUID.randomUUID();
    var sagaId = start(bookingId);
    coordinator.drive(sagaId);
    jdbc.update("UPDATE saga_instances SET status = 'MANUAL_REVIEW' WHERE id = ?", sagaId);

    coordinator.compensate(sagaId);
    coordinator.drive(sagaId);

    assertThat(statusOf(sagaId)).isEqualTo(SagaStatus.COMPENSATED);
    verify(payments).refund(anyString(), eq(paymentId));
    verify(payments, never()).voidAuthorization(anyString(), any());
    verify(inventory, never()).release(anyString(), any());
  }

  @Test
  void onlyASagaWaitingForAPersonCanBeCompensated() {
    var sagaId = start(UUID.randomUUID());
    coordinator.drive(sagaId);

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> coordinator.compensate(sagaId))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aVoidOfAPaymentThatIsNotAuthorizedHasNothingToUndoButARefusedReleaseAsksAPerson() {
    var bookingId = UUID.randomUUID();
    org.mockito.Mockito.doThrow(new ParticipantRejectedException(409, "hold released", null))
        .when(inventory)
        .confirm("item-1", bookingId);
    when(payments.voidAuthorization(anyString(), eq(paymentId)))
        .thenThrow(new ParticipantRejectedException(409, "not authorized", null));
    org.mockito.Mockito.doThrow(new ParticipantRejectedException(409, "units sold", null))
        .when(inventory)
        .release("item-1", bookingId);
    var sagaId = start(bookingId);

    coordinator.drive(sagaId);

    var saga = coordinator.find(sagaId).orElseThrow();
    assertThat(saga.getStatus()).isEqualTo(SagaStatus.MANUAL_REVIEW);
    assertThat(saga.getFailureReason()).contains("RELEASE_INVENTORY");
    assertThat(coordinator.stepsOf(sagaId))
        .extracting(s -> s.getStepName() + ":" + s.getStatus())
        .contains("VOID_PAYMENT:COMPENSATED", "RELEASE_INVENTORY:FAILED");
    verify(bookings, never()).expire(any());
  }

  @Test
  void aCompensationThatKeepsFailingOpensTheCircuitAndStopsCallingTheService() {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    for (var i = 0; i < 5; i++) {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  guard.call(
                      "flaky",
                      () -> {
                        calls.incrementAndGet();
                        throw new ParticipantUnavailableException("down", null);
                      }))
          .isInstanceOf(ParticipantUnavailableException.class);
    }

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> guard.call("flaky", () -> calls.incrementAndGet()))
        .isInstanceOf(ParticipantUnavailableException.class)
        .hasMessageContaining("circuit is open");
    assertThat(calls).hasValue(5);
    // A "no" is an answer and does not count against the service
    for (var i = 0; i < 10; i++) {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  guard.call(
                      "picky",
                      () -> {
                        throw new ParticipantRejectedException(409, "no", null);
                      }))
          .isInstanceOf(ParticipantRejectedException.class);
    }
    assertThat(guard.call("picky", () -> "still closed")).isEqualTo("still closed");
  }

  private static final String START_BODY =
      "{\"bookingId\":\"%s\",\"userId\":\"u1\",\"itemId\":\"item-1\",\"quantity\":2,"
          + "\"amountMinor\":25800,\"currency\":\"USD\",\"paymentToken\":\"tok_visa\","
          + "\"email\":\"u1@example.com\"}";

  @Test
  void theApiStartsASagaRunsItAndShowsIt() throws Exception {
    var bookingId = UUID.randomUUID();
    var result =
        http.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                        "/api/v1/sagas")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content(START_BODY.formatted(bookingId)))
            .andExpect(
                org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                    .isAccepted())
            .andReturn();
    var location = result.getResponse().getHeader("Location");
    var sagaId = UUID.fromString(location.substring(location.lastIndexOf('/') + 1));

    await().atMost(Duration.ofSeconds(20)).until(() -> statusOf(sagaId) == SagaStatus.COMPLETED);

    http.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/sagas/{id}", sagaId))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.status")
                .value("COMPLETED"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.steps.length()")
                .value(5));
    http.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/v1/sagas/{id}/compensate", sagaId))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isConflict());
  }

  @Test
  void theApiRefusesBadRequestsAndUnknownSagas() throws Exception {
    http.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/api/v1/sagas")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"bookingId\":\"" + UUID.randomUUID() + "\"}"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isBadRequest());
    http.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/sagas/{id}", UUID.randomUUID()))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isNotFound());
  }

  @Test
  void aJobCursorOnlyMovesForward() {
    var job = "test-" + UUID.randomUUID();
    assertThat(cursors.load(job)).isEmpty();
    var at = Instant.parse("2026-02-01T10:00:00.123456Z");
    var first = new Position(at, new UUID(0, 5));

    cursors.advance(job, first);
    assertThat(cursors.load(job)).contains(first);

    cursors.advance(job, new Position(at.minusSeconds(1), new UUID(0, 9)));
    assertThat(cursors.load(job)).contains(first);

    var later = new Position(at, new UUID(0, 6));
    cursors.advance(job, later);
    assertThat(cursors.load(job)).contains(later);
  }

  @Test
  void theReconciliationGoesOnWhereItsLastRunStopped() {
    jdbc.update("DELETE FROM job_cursors WHERE job = ?", PaymentReconciliation.JOB);
    var settled =
        new CapturedPayment(
            UUID.randomUUID(),
            UUID.randomUUID(),
            100,
            "USD",
            Instant.parse("2026-02-01T10:00:00Z"));
    when(payments.capturedAfter(any(), org.mockito.ArgumentMatchers.isNull(), anyInt()))
        .thenReturn(List.of(settled));
    when(bookings.find(settled.bookingId()))
        .thenReturn(
            Optional.of(new BookingClient.Booking(settled.bookingId(), "CONFIRMED", "item-1")));

    reconciliation.reconcile();
    reconciliation.reconcile();

    verify(payments).capturedAfter(any(), eq(settled.position()), anyInt());
  }
}
