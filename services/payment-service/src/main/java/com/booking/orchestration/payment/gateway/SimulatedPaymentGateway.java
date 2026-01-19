package com.booking.orchestration.payment.gateway;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * A stand-in for the provider until one is chosen: it approves, except for tokens that ask for
 * something else. Like a real gateway it answers a repeated key with the first result.
 *
 * <ul>
 *   <li>`tok_decline`: the card is refused
 *   <li>`tok_unknown`: the first call gets no usable answer, a repeat is approved
 * </ul>
 */
@Component
class SimulatedPaymentGateway implements PaymentGateway {

  private final Map<String, Result> answered = new ConcurrentHashMap<>();
  private final Map<String, Boolean> timedOut = new ConcurrentHashMap<>();

  @Override
  public Result authorize(String idempotencyKey, String token, long amountMinor, String currency) {
    if (token != null
        && token.startsWith("tok_unknown")
        && timedOut.putIfAbsent(idempotencyKey, true) == null) {
      return Result.unknown("gateway timeout");
    }
    return answered.computeIfAbsent(
        idempotencyKey,
        key ->
            token != null && token.startsWith("tok_decline")
                ? new Result(
                    Outcome.DECLINED, null, Map.of("status", "declined", "reason", "card_declined"))
                : approved("auth_", amountMinor, currency));
  }

  @Override
  public Result capture(
      String idempotencyKey, String reference, long amountMinor, String currency) {
    return answered.computeIfAbsent(idempotencyKey, key -> approved("cap_", amountMinor, currency));
  }

  @Override
  public Result voidAuthorization(String idempotencyKey, String reference) {
    return answered.computeIfAbsent(
        idempotencyKey,
        key ->
            new Result(
                Outcome.APPROVED, reference, Map.of("status", "voided", "reference", reference)));
  }

  private static Result approved(String prefix, long amountMinor, String currency) {
    var reference = prefix + java.util.UUID.randomUUID();
    return new Result(
        Outcome.APPROVED,
        reference,
        Map.of(
            "status", "approved",
            "reference", reference,
            "amountMinor", amountMinor,
            "currency", currency));
  }
}
