package com.booking.orchestration.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.payment.error.ErrorCode;
import com.booking.orchestration.payment.error.PaymentException;

class PaymentTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private static Payment newPayment() {
    return Payment.authorizing(UUID.randomUUID(), UUID.randomUUID(), "u", 500, "USD", NOW);
  }

  @Test
  void movesThroughAuthorizeAndCapture() {
    var payment = newPayment();

    assertThat(payment.authorized("ref-1", NOW)).isTrue();
    assertThat(payment.beginCapture(NOW)).isTrue();
    assertThat(payment.captured(NOW)).isTrue();

    assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CAPTURED);
    assertThat(payment.getGatewayRef()).isEqualTo("ref-1");
  }

  @Test
  void keepsBrandAndLastFourOfTheCard() {
    var payment = newPayment();

    payment.authorized("ref-1", new CardDisplay("visa", "4242"), NOW);

    assertThat(payment.getCardBrand()).isEqualTo("visa");
    assertThat(payment.getCardLast4()).isEqualTo("4242");
    assertThat(newPayment().getCardLast4()).isNull();
  }

  @Test
  void repeatingATransitionChangesNothing() {
    var payment = newPayment();
    payment.authorized("ref-1", NOW);

    assertThat(payment.authorized("ref-2", NOW)).isFalse();
    assertThat(payment.getGatewayRef()).isEqualTo("ref-1");
  }

  @Test
  void anAmbiguousAuthorizationCanBeTriedAgain() {
    var payment = newPayment();
    payment.authorizationUnknown(NOW);

    assertThat(payment.retryAuthorization(NOW)).isTrue();
    assertThat(payment.getStatus()).isEqualTo(PaymentStatus.AUTHORIZING);
  }

  @Test
  void cannotCaptureWithoutAuthorization() {
    var payment = newPayment();

    assertThatThrownBy(() -> payment.beginCapture(NOW))
        .isInstanceOfSatisfying(
            PaymentException.class,
            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.INVALID_STATE));
  }

  @Test
  void cannotVoidOnceCaptureBegan() {
    var payment = newPayment();
    payment.authorized("ref-1", NOW);
    payment.beginCapture(NOW);

    assertThatThrownBy(() -> payment.voided(NOW)).isInstanceOf(PaymentException.class);
  }

  @Test
  void everyTransitionIsRepeatableOnceDone() {
    var declined = newPayment();
    declined.declined(NOW);
    assertThat(declined.declined(NOW)).isFalse();

    var unknown = newPayment();
    unknown.authorizationUnknown(NOW);
    assertThat(unknown.authorizationUnknown(NOW)).isFalse();

    var failed = newPayment();
    failed.authorized("r", NOW);
    failed.beginCapture(NOW);
    assertThat(failed.beginCapture(NOW)).isFalse();
    failed.failed(NOW);
    assertThat(failed.failed(NOW)).isFalse();

    var captured = newPayment();
    captured.authorized("r", NOW);
    captured.beginCapture(NOW);
    captured.captured(NOW);
    assertThat(captured.captured(NOW)).isFalse();

    var voided = newPayment();
    voided.authorized("r", NOW);
    voided.voided(NOW);
    assertThat(voided.voided(NOW)).isFalse();
    assertThat(newPayment().retryAuthorization(NOW)).isFalse();
  }

  @Test
  void refusesTransitionsFromTheWrongState() {
    var declined = newPayment();
    declined.declined(NOW);

    assertThatThrownBy(() -> declined.authorized("r", NOW)).isInstanceOf(PaymentException.class);
    assertThatThrownBy(() -> declined.authorizationUnknown(NOW))
        .isInstanceOf(PaymentException.class);
    assertThatThrownBy(() -> declined.retryAuthorization(NOW)).isInstanceOf(PaymentException.class);
    assertThatThrownBy(() -> newPayment().captured(NOW)).isInstanceOf(PaymentException.class);
    assertThatThrownBy(() -> newPayment().failed(NOW)).isInstanceOf(PaymentException.class);
    assertThatThrownBy(() -> newPayment().voided(NOW)).isInstanceOf(PaymentException.class);
  }
}
