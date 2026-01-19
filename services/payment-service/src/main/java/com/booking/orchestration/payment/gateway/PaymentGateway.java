package com.booking.orchestration.payment.gateway;

import java.util.Map;

/**
 * The external payment provider. Every call carries the key that makes it safe to repeat: the
 * gateway does the work once and answers a repeat with the first result.
 */
public interface PaymentGateway {

  /** What the gateway said; UNKNOWN when it did not answer or the answer was unclear. */
  enum Outcome {
    APPROVED,
    DECLINED,
    UNKNOWN
  }

  /**
   * @param reference the gateway's id for the authorization, when it approved
   * @param payload the response, reduced to the fields that are safe to store
   */
  record Result(Outcome outcome, String reference, Map<String, Object> payload) {

    public Result {
      payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    public static Result unknown(String reason) {
      return new Result(Outcome.UNKNOWN, null, Map.of("reason", reason));
    }
  }

  /**
   * Reserves the amount on the customer's instrument. `token` is the client-side one-time token.
   */
  Result authorize(String idempotencyKey, String token, long amountMinor, String currency);

  /** Takes the money of an earlier authorization. */
  Result capture(String idempotencyKey, String reference, long amountMinor, String currency);

  /** Releases an authorization that will not be captured. */
  Result voidAuthorization(String idempotencyKey, String reference);
}
