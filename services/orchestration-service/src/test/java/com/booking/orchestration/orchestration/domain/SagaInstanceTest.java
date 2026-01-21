package com.booking.orchestration.orchestration.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class SagaInstanceTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private SagaInstance saga() {
    return SagaInstance.start(
        UUID.randomUUID(),
        UUID.randomUUID(),
        Map.of("amountMinor", 2500, "userId", "u1", "paymentToken", "tok"),
        NOW);
  }

  @Test
  void startsDueAtOnce() {
    var saga = saga();

    assertThat(saga.getStatus()).isEqualTo(SagaStatus.STARTED);
    assertThat(saga.getNextActionAt()).isEqualTo(NOW);
    assertThat(saga.number("amountMinor")).isEqualTo(2500);
    assertThat(saga.text("userId")).isEqualTo("u1");
    assertThat(saga.text("missing")).isNull();
  }

  @Test
  void aRetryWaitsAndCountsThenMovingOnStartsFresh() {
    var saga = saga();

    saga.retryAfter(Duration.ofSeconds(5), "down", NOW);
    assertThat(saga.getStepAttempts()).isEqualTo(1);
    assertThat(saga.getNextActionAt()).isEqualTo(NOW.plusSeconds(5));
    assertThat(saga.getFailureReason()).isEqualTo("down");

    saga.moveTo(SagaStatus.CAPTURING, NOW);
    assertThat(saga.getStepAttempts()).isZero();
    assertThat(saga.getFailureReason()).isNull();
    assertThat(saga.getCompletedAt()).isNull();

    saga.moveTo(SagaStatus.COMPLETED, NOW);
    assertThat(saga.getCompletedAt()).isEqualTo(NOW);
  }

  @Test
  void aLeaseHoldsTheSagaBackAndReviewNeedsAPerson() {
    var saga = saga();

    saga.lease(Duration.ofSeconds(60), NOW);
    assertThat(saga.getNextActionAt()).isEqualTo(NOW.plusSeconds(60));

    saga.needsReview("x".repeat(600), NOW);
    assertThat(saga.getStatus()).isEqualTo(SagaStatus.MANUAL_REVIEW);
    assertThat(saga.getFailureReason()).hasSize(500);
  }

  @Test
  void changesToThePayloadAreSeenAndTheTokenCanBeDropped() {
    var saga = saga();

    saga.putPayload("paymentToken", null);
    saga.putPayload("email", "u1@example.com");
    saga.assignPaymentIfKnown(null);
    assertThat(saga.getPaymentId()).isNull();
    var payment = UUID.randomUUID();
    saga.assignPaymentIfKnown(payment);
    saga.assignPaymentIfKnown(UUID.randomUUID());

    assertThat(saga.getPayload()).doesNotContainKey("paymentToken").containsKey("email");
    assertThat(saga.getPaymentId()).isEqualTo(payment);
  }

  @Test
  void knowsWhichStatusesAreFinishedPastThePivotOrNeedAPerson() {
    assertThat(SagaStatus.COMPLETED.isFinished()).isTrue();
    assertThat(SagaStatus.COMPENSATING.isFinished()).isFalse();
    assertThat(SagaStatus.CAPTURING.isPastPivot()).isTrue();
    assertThat(SagaStatus.CONFIRMING_INVENTORY.isPastPivot()).isFalse();
    assertThat(SagaStatus.MANUAL_REVIEW.needsPerson()).isTrue();
    assertThat(SagaStatus.recoverable())
        .doesNotContain(SagaStatus.MANUAL_REVIEW, SagaStatus.COMPLETED);
  }
}
