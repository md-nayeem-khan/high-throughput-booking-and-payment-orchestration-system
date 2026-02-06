package com.booking.orchestration.payment.gateway;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * A stand-in for the provider until one is chosen: it approves, except for tokens that ask for
 * something else. Like a real gateway it answers a repeated key with the first result.
 *
 * <p>This is the mock gateway: it is the default (`payment.gateway.mode=simulated`).
 *
 * <ul>
 *   <li>`tok_decline`: the card is refused
 *   <li>`tok_unknown`: the first call gets no usable answer, a repeat is approved
 * </ul>
 */
@Component("providerGateway")
@ConditionalOnProperty(
    name = "payment.gateway.mode",
    havingValue = "simulated",
    matchIfMissing = true)
public class SimulatedPaymentGateway implements PaymentGateway {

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
                : withCard(approved("auth_", amountMinor, currency)));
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

  @Override
  public Result refund(String idempotencyKey, String reference, long amountMinor, String currency) {
    return answered.computeIfAbsent(idempotencyKey, key -> approved("ref_", amountMinor, currency));
  }

  @Override
  public Result status(String reference) {
    var known =
        answered.values().stream()
            .anyMatch(r -> reference != null && reference.equals(r.reference()));
    return known
        ? new Result(
            Outcome.APPROVED, reference, Map.of("status", "approved", "reference", reference))
        : new Result(Outcome.DECLINED, null, Map.of("status", "not_found"));
  }

  /** The simulator signs nothing: a webhook is accepted when its signature is `simulated`. */
  @Override
  public boolean verifyWebhook(String rawBody, String signatureHeader) {
    return "simulated".equals(signatureHeader);
  }

  /** Like a provider, it tells which card paid: brand and last four digits only. */
  private static Result withCard(Result approved) {
    var payload = new java.util.HashMap<>(approved.payload());
    payload.put("card", Map.of("brand", "visa", "last4", "4242"));
    return new Result(approved.outcome(), approved.reference(), payload);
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
