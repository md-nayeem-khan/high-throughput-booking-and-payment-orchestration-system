package com.booking.orchestration.orchestration.saga;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.crypto.FieldCipher;
import com.booking.orchestration.orchestration.client.BookingClient;
import com.booking.orchestration.orchestration.client.InventoryClient;
import com.booking.orchestration.orchestration.client.ParticipantRejectedException;
import com.booking.orchestration.orchestration.client.ParticipantUnavailableException;
import com.booking.orchestration.orchestration.client.PaymentClient;
import com.booking.orchestration.orchestration.domain.SagaInstance;

import lombok.RequiredArgsConstructor;

/**
 * The calls of the saga: the four forward steps and the three compensations. They only talk to the
 * participants and say how it went; what happens to the saga next is {@link SagaCoordinator}'s
 * decision. Every call is idempotent: its key is derived from the saga, so repeating it is safe.
 */
@Component
@RequiredArgsConstructor
class SagaSteps {

  static final String AUTHORIZE = "AUTHORIZE_PAYMENT";
  static final String CONFIRM_INVENTORY = "CONFIRM_INVENTORY";
  static final String CONFIRM_BOOKING = "CONFIRM_BOOKING";
  static final String CAPTURE = "CAPTURE_PAYMENT";
  static final String NOTIFY = "SEND_NOTIFICATION";
  static final String VOID = "VOID_PAYMENT";
  static final String REFUND = "REFUND_PAYMENT";
  static final String RELEASE = "RELEASE_INVENTORY";
  static final String EXPIRE = "EXPIRE_BOOKING";

  /** How a call went. */
  enum Kind {
    /** The step is done. */
    DONE,
    /** A definite no: asking again will not help. */
    REJECTED,
    /** The participant has not decided or did not answer: ask again later. */
    RETRY,
    /** The payment gateway refused the card. */
    DECLINED
  }

  /**
   * @param paymentId the payment, when the Payment Service named one
   */
  record Outcome(Kind kind, String detail, UUID paymentId, Map<String, Object> reply) {

    static Outcome done(UUID paymentId, Map<String, Object> reply) {
      return new Outcome(Kind.DONE, null, paymentId, reply);
    }

    static Outcome done() {
      return done(null, Map.of());
    }

    static Outcome retry(String detail, UUID paymentId) {
      return new Outcome(Kind.RETRY, detail, paymentId, Map.of());
    }
  }

  private final PaymentClient payments;
  private final InventoryClient inventory;
  private final BookingClient bookings;
  private final CompensationGuard guard;
  private final FieldCipher cipher;

  Outcome authorize(SagaInstance saga) {
    var token = SagaSecrets.open(cipher, saga, "paymentToken");
    if (token == null) {
      // Only after the payment was authorized is the token dropped, so this is a saga gone wrong
      return new Outcome(Kind.REJECTED, "no payment token", null, Map.of());
    }
    return payment(
        () ->
            payments.authorize(
                key(saga, "authorize"),
                saga.getBookingId(),
                saga.text("userId"),
                saga.number("amountMinor"),
                saga.text("currency"),
                token),
        "AUTHORIZED",
        "DECLINED");
  }

  Outcome capture(SagaInstance saga) {
    return payment(
        () -> payments.capture(key(saga, "capture"), saga.getPaymentId()), "CAPTURED", "FAILED");
  }

  Outcome confirmInventory(SagaInstance saga) {
    return plain(() -> inventory.confirm(saga.text("itemId"), saga.getBookingId()));
  }

  Outcome confirmBooking(SagaInstance saga) {
    return plain(() -> bookings.confirm(saga.getBookingId()));
  }

  // The compensations go through the circuit breaker of their participant

  Outcome voidPayment(SagaInstance saga) {
    return compensation(
        "payment",
        () -> payments.voidAuthorization(key(saga, "void"), saga.getPaymentId()),
        "VOIDED");
  }

  Outcome refund(SagaInstance saga) {
    return compensation(
        "payment", () -> payments.refund(key(saga, "refund"), saga.getPaymentId()), "REFUNDED");
  }

  Outcome release(SagaInstance saga) {
    return plain(
        () ->
            guard.call(
                "inventory",
                () -> {
                  inventory.release(saga.text("itemId"), saga.getBookingId());
                  return null;
                }));
  }

  Outcome expire(SagaInstance saga) {
    return plain(
        () ->
            guard.call(
                "booking",
                () -> {
                  bookings.expire(saga.getBookingId());
                  return null;
                }));
  }

  static String key(SagaInstance saga, String operation) {
    return "saga-" + saga.getId() + "-" + operation;
  }

  /** A call to the Payment Service: `good` is the status that finishes the step. */
  private Outcome payment(
      java.util.function.Supplier<PaymentClient.Payment> call, String good, String refused) {
    try {
      var payment = call.get();
      if (good.equals(payment.status())) {
        return Outcome.done(payment.paymentId(), Map.of("status", payment.status()));
      }
      if (refused.equals(payment.status())) {
        return new Outcome(
            "DECLINED".equals(refused) ? Kind.DECLINED : Kind.REJECTED,
            "payment " + payment.status(),
            payment.paymentId(),
            Map.of("status", payment.status()));
      }
      // AUTH_UNKNOWN, CAPTURING, ...: the gateway has not decided
      return Outcome.retry("payment " + payment.status(), payment.paymentId());
    } catch (ParticipantRejectedException e) {
      return new Outcome(Kind.REJECTED, e.getMessage(), null, Map.of("httpStatus", e.status()));
    } catch (ParticipantUnavailableException e) {
      return Outcome.retry(e.getMessage(), null);
    }
  }

  private Outcome compensation(
      String participant, java.util.function.Supplier<PaymentClient.Payment> call, String good) {
    try {
      var payment = guard.call(participant, call);
      if (good.equals(payment.status())) {
        return Outcome.done(payment.paymentId(), Map.of("status", payment.status()));
      }
      return Outcome.retry("payment " + payment.status(), payment.paymentId());
    } catch (ParticipantRejectedException e) {
      return new Outcome(Kind.REJECTED, e.getMessage(), null, Map.of("httpStatus", e.status()));
    } catch (ParticipantUnavailableException e) {
      return Outcome.retry(e.getMessage(), null);
    }
  }

  private Outcome plain(Runnable call) {
    try {
      call.run();
      return Outcome.done();
    } catch (ParticipantRejectedException e) {
      return new Outcome(Kind.REJECTED, e.getMessage(), null, Map.of("httpStatus", e.status()));
    } catch (ParticipantUnavailableException e) {
      return Outcome.retry(e.getMessage(), null);
    }
  }
}
