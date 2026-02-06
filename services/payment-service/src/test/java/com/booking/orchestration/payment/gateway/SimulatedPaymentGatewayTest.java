package com.booking.orchestration.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SimulatedPaymentGatewayTest {

  private final SimulatedPaymentGateway gateway = new SimulatedPaymentGateway();

  @Test
  void answersARepeatedKeyWithTheFirstResult() {
    var first = gateway.authorize("k1", "tok_ok", 100, "USD");
    var again = gateway.authorize("k1", "tok_ok", 100, "USD");

    assertThat(first.outcome()).isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(again).isEqualTo(first);
    assertThat(first.payload())
        .containsEntry("card", java.util.Map.of("brand", "visa", "last4", "4242"));
  }

  @Test
  void declinesAndTimesOutOnRequest() {
    assertThat(gateway.authorize("k2", "tok_decline", 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.DECLINED);
    assertThat(gateway.authorize("k3", "tok_unknown", 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.UNKNOWN);
    assertThat(gateway.authorize("k3", "tok_unknown", 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(gateway.authorize("k4", null, 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
  }

  @Test
  void capturesVoidsAndRefunds() {
    assertThat(gateway.capture("c1", "auth_1", 100, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(gateway.voidAuthorization("v1", "auth_1").payload())
        .containsEntry("status", "voided");
    assertThat(gateway.refund("r1", "cap_1", 100, "USD").reference()).startsWith("ref_");
  }

  @Test
  void knowsTheReferencesItIssued() {
    var reference = gateway.authorize("k5", "tok_ok", 100, "USD").reference();

    assertThat(gateway.status(reference).outcome()).isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(gateway.status("auth_other").outcome()).isEqualTo(PaymentGateway.Outcome.DECLINED);
    assertThat(gateway.status(null).outcome()).isEqualTo(PaymentGateway.Outcome.DECLINED);
  }

  @Test
  void acceptsOnlyItsOwnWebhookSignature() {
    assertThat(gateway.verifyWebhook("{}", "simulated")).isTrue();
    assertThat(gateway.verifyWebhook("{}", "other")).isFalse();
  }
}
