package com.booking.orchestration.payment.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.common.datasource.ReplicaRead;
import com.booking.orchestration.payment.domain.CardDisplay;
import com.booking.orchestration.payment.domain.Payment;
import com.booking.orchestration.payment.domain.PaymentRepository;
import com.booking.orchestration.payment.domain.PaymentStatus;
import com.booking.orchestration.payment.domain.PaymentTransaction;
import com.booking.orchestration.payment.domain.PaymentTransactionRepository;
import com.booking.orchestration.payment.domain.TransactionType;
import com.booking.orchestration.payment.error.ErrorCode;
import com.booking.orchestration.payment.error.PaymentException;
import com.booking.orchestration.payment.gateway.PaymentGateway;
import com.booking.orchestration.payment.gateway.PaymentGateway.Outcome;
import com.booking.orchestration.payment.gateway.PaymentGateway.Result;
import com.booking.orchestration.payment.idempotency.IdempotencyStore;
import com.booking.orchestration.payment.idempotency.StoredResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Two-phase payment: authorize, then capture (or void). Each gateway call is recorded and committed
 * before it is made and completed after it, so a crash in between is repaired by repeating the
 * request: the repeat reuses the gateway key and the gateway answers with its first result.
 * Transactions are explicit because no gateway call may run inside one.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

  private static final int CREATED = 201;
  private static final int OK = 200;
  private static final int ACCEPTED = 202;

  /** The states in which uq_payments_active no longer counts an attempt as live. */
  private static final Set<PaymentStatus> FINISHED =
      Set.of(
          PaymentStatus.DECLINED,
          PaymentStatus.FAILED,
          PaymentStatus.VOIDED,
          PaymentStatus.REFUNDED,
          PaymentStatus.CAPTURED);

  /** Only these fields of a gateway response are stored. */
  private static final Set<String> STORABLE_FIELDS =
      Set.of("status", "reference", "amountMinor", "currency", "reason", "code");

  /** What a caller asks for when it starts a payment. */
  public record Authorization(
      UUID bookingId, String userId, long amountMinor, String currency, String paymentToken) {}

  /** A payment, and whether the gateway still has to be asked. */
  private record Step(UUID paymentId, boolean callGateway) {}

  private final PaymentRepository payments;
  private final PaymentTransactionRepository transactions;
  private final PaymentGateway gateway;
  private final IdempotencyStore idempotency;
  private final TransactionTemplate tx;
  private final ObjectMapper json;
  private final Clock clock;
  private final MeterRegistry meters;
  private final PaymentEvents events;

  /** The scope of the idempotency keys of a user's authorizations. */
  public static String authorizeScope(String userId) {
    return userId;
  }

  /** The scope of the idempotency keys of the later calls on a payment. */
  public static String scopeOf(UUID paymentId) {
    return "payment:" + paymentId;
  }

  /** Starts a payment under `paymentId` and asks the gateway to authorize it. */
  public StoredResponse authorize(UUID paymentId, String key, Authorization request) {
    var scope = authorizeScope(request.userId());
    Step step;
    try {
      step = inTx(status -> beginAuthorization(paymentId, request));
    } catch (DataIntegrityViolationException e) {
      // uq_payments_active: another attempt for the booking got in between the check and the insert
      throw new PaymentException(
          ErrorCode.PAYMENT_IN_PROGRESS, "A payment attempt for this booking is in progress.", e);
    }
    if (!step.callGateway()) {
      return inTx(status -> respond(scope, key, paymentId, CREATED));
    }
    var idemKey = PaymentTransaction.idemKey(paymentId, TransactionType.AUTHORIZE);
    var result =
        call(
            "authorize",
            () ->
                gateway.authorize(
                    idemKey, request.paymentToken(), request.amountMinor(), request.currency()));
    return inTx(
        status -> {
          var payment = payments.findById(paymentId).orElseThrow();
          var transaction =
              transactions
                  .findByPaymentIdAndType(paymentId, TransactionType.AUTHORIZE)
                  .orElseThrow();
          var now = clock.instant();
          switch (result.outcome()) {
            case APPROVED -> {
              payment.authorized(
                  result.reference(), CardDisplay.from(result.payload()).orElse(null), now);
              events.authorized(payment);
              transaction.succeed(sanitize(result.payload()), now);
            }
            case DECLINED -> {
              payment.declined(now);
              transaction.fail(sanitize(result.payload()), now);
            }
            case UNKNOWN -> payment.authorizationUnknown(now);
          }
          payments.save(payment);
          transactions.save(transaction);
          return respond(scope, key, paymentId, CREATED);
        });
  }

  /** Takes the money of an authorized payment. */
  public StoredResponse capture(UUID paymentId, String key) {
    var scope = scopeOf(paymentId);
    var payment =
        inTx(
            status -> {
              var current = find(paymentId);
              if (current.getStatus() == PaymentStatus.CAPTURED) {
                return current;
              }
              var now = clock.instant();
              if (current.beginCapture(now)) {
                payments.save(current);
              }
              recordCall(
                  current,
                  TransactionType.CAPTURE,
                  Map.of(
                      "amountMinor", current.getAmountMinor(),
                      "currency", current.getCurrency(),
                      "reference", current.getGatewayRef()));
              return current;
            });
    if (payment.getStatus() == PaymentStatus.CAPTURED) {
      return inTx(status -> respond(scope, key, paymentId, OK));
    }
    var result =
        call(
            "capture",
            () ->
                gateway.capture(
                    PaymentTransaction.idemKey(paymentId, TransactionType.CAPTURE),
                    payment.getGatewayRef(),
                    payment.getAmountMinor(),
                    payment.getCurrency()));
    return inTx(
        status -> {
          var current = find(paymentId);
          var transaction =
              transactions.findByPaymentIdAndType(paymentId, TransactionType.CAPTURE).orElseThrow();
          var now = clock.instant();
          switch (result.outcome()) {
            case APPROVED -> {
              current.captured(now);
              events.captured(current);
              transaction.succeed(sanitize(result.payload()), now);
            }
            case DECLINED -> {
              current.failed(now);
              transaction.fail(sanitize(result.payload()), now);
            }
            case UNKNOWN -> {
              // Stays CAPTURING: repeating the request asks again under the same key
            }
          }
          payments.save(current);
          transactions.save(transaction);
          return respond(scope, key, paymentId, OK);
        });
  }

  /** Releases an authorization that will not be captured. */
  public StoredResponse voidPayment(UUID paymentId, String key) {
    var scope = scopeOf(paymentId);
    var payment =
        inTx(
            status -> {
              var current = find(paymentId);
              if (current.getStatus() != PaymentStatus.VOIDED) {
                if (current.getStatus() != PaymentStatus.AUTHORIZED) {
                  throw new PaymentException(
                      ErrorCode.INVALID_STATE,
                      "A " + current.getStatus() + " payment cannot be voided.");
                }
                recordCall(
                    current, TransactionType.VOID, Map.of("reference", current.getGatewayRef()));
              }
              return current;
            });
    if (payment.getStatus() == PaymentStatus.VOIDED) {
      return inTx(status -> respond(scope, key, paymentId, OK));
    }
    var result =
        call(
            "void",
            () ->
                gateway.voidAuthorization(
                    PaymentTransaction.idemKey(paymentId, TransactionType.VOID),
                    payment.getGatewayRef()));
    return inTx(
        status -> {
          var current = find(paymentId);
          var transaction =
              transactions.findByPaymentIdAndType(paymentId, TransactionType.VOID).orElseThrow();
          if (result.outcome() == Outcome.APPROVED) {
            var now = clock.instant();
            current.voided(now);
            transaction.succeed(sanitize(result.payload()), now);
            payments.save(current);
            transactions.save(transaction);
          }
          // Otherwise the authorization stays, and repeating the request asks again
          return respond(scope, key, paymentId, OK);
        });
  }

  /** Gives back the money of a captured payment (compensation after the pivot). */
  public StoredResponse refund(UUID paymentId, String key) {
    var scope = scopeOf(paymentId);
    var payment =
        inTx(
            status -> {
              var current = find(paymentId);
              if (current.getStatus() != PaymentStatus.REFUNDED) {
                if (current.getStatus() != PaymentStatus.CAPTURED) {
                  throw new PaymentException(
                      ErrorCode.INVALID_STATE,
                      "A " + current.getStatus() + " payment cannot be refunded.");
                }
                recordCall(
                    current,
                    TransactionType.REFUND,
                    Map.of(
                        "amountMinor", current.getAmountMinor(),
                        "currency", current.getCurrency(),
                        "reference", current.getGatewayRef()));
              }
              return current;
            });
    if (payment.getStatus() == PaymentStatus.REFUNDED) {
      return inTx(status -> respond(scope, key, paymentId, OK));
    }
    var result =
        call(
            "refund",
            () ->
                gateway.refund(
                    PaymentTransaction.idemKey(paymentId, TransactionType.REFUND),
                    payment.getGatewayRef(),
                    payment.getAmountMinor(),
                    payment.getCurrency()));
    return inTx(
        status -> {
          var current = find(paymentId);
          var transaction =
              transactions.findByPaymentIdAndType(paymentId, TransactionType.REFUND).orElseThrow();
          if (result.outcome() == Outcome.APPROVED) {
            var now = clock.instant();
            current.refunded(now);
            events.refunded(current);
            transaction.succeed(sanitize(result.payload()), now);
            payments.save(current);
            transactions.save(transaction);
          }
          // Otherwise the payment stays CAPTURED, and repeating the request asks again
          return respond(scope, key, paymentId, OK);
        });
  }

  /** From a read replica that has the caller's own changes, or the primary. */
  @ReplicaRead
  public PaymentView get(UUID paymentId) {
    return view(find(paymentId));
  }

  /** Where a page of captured payments starts: after the one that changed at `updatedAt`. */
  public record CapturedCursor(Instant updatedAt, UUID paymentId) {

    /** Before every payment. */
    public static final CapturedCursor START = new CapturedCursor(Instant.EPOCH, new UUID(0, 0));
  }

  /**
   * Money taken more than `grace` ago, oldest first, after `cursor`: for the reconciliation, which
   * asks what became of it and walks forward through them instead of rereading the oldest.
   */
  @ReplicaRead(ownWrites = false) // older than the grace, which is far longer than max-lag
  public List<Payment> capturedBefore(java.time.Duration grace, CapturedCursor cursor, int limit) {
    return payments.findCapturedAfter(
        clock.instant().minus(grace), cursor.updatedAt(), cursor.paymentId(), limit);
  }

  @ReplicaRead
  public List<PaymentView> forBooking(UUID bookingId) {
    return payments.findByBookingIdOrderByCreatedAtDesc(bookingId).stream()
        .map(this::view)
        .toList();
  }

  /** The id of the payment in a stored response. */
  public String idIn(String body) {
    try {
      return json.readTree(body).path("paymentId").asText();
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private Step beginAuthorization(UUID paymentId, Authorization request) {
    var existing = payments.findById(paymentId);
    if (existing.isPresent()) {
      // A repeat of a request that got this far
      var payment = existing.get();
      if (payment.retryAuthorization(clock.instant())) {
        payments.save(payment);
      }
      return new Step(paymentId, payment.getStatus() == PaymentStatus.AUTHORIZING);
    }
    if (payments.existsByBookingIdAndStatus(request.bookingId(), PaymentStatus.CAPTURED)) {
      throw new PaymentException(ErrorCode.INVALID_STATE, "This booking is already paid.");
    }
    if (payments.findFirstByBookingIdAndStatusNotIn(request.bookingId(), FINISHED).isPresent()) {
      throw new PaymentException(
          ErrorCode.PAYMENT_IN_PROGRESS, "A payment attempt for this booking is in progress.");
    }
    var payment =
        payments.saveAndFlush(
            Payment.authorizing(
                paymentId,
                request.bookingId(),
                request.userId(),
                request.amountMinor(),
                request.currency(),
                clock.instant()));
    recordCall(
        payment,
        TransactionType.AUTHORIZE,
        Map.of(
            "bookingId", request.bookingId().toString(),
            "amountMinor", request.amountMinor(),
            "currency", request.currency()));
    return new Step(paymentId, true);
  }

  /** Records a call before it is made, unless an earlier run of the request did. */
  private void recordCall(Payment payment, TransactionType type, Map<String, Object> request) {
    if (transactions.findByPaymentIdAndType(payment.getId(), type).isEmpty()) {
      transactions.save(PaymentTransaction.pending(payment, type, request, clock.instant()));
    }
  }

  /**
   * Answers with the payment as it is now. A call that is still undecided is `202` and is not
   * stored, so that repeating the request goes on with it.
   */
  private StoredResponse respond(String scope, String key, UUID paymentId, int status) {
    var payment = find(paymentId);
    var body = toJson(view(payment));
    var undecided =
        payment.getStatus() == PaymentStatus.AUTH_UNKNOWN
            || payment.getStatus() == PaymentStatus.CAPTURING
            || payment.getStatus() == PaymentStatus.AUTHORIZING
            || voidPending(payment)
            || refundPending(payment);
    if (undecided) {
      idempotency.releaseLease(scope, key);
      return new StoredResponse(ACCEPTED, body, false);
    }
    idempotency.complete(scope, key, status, body);
    return new StoredResponse(status, body, false);
  }

  private boolean refundPending(Payment payment) {
    return payment.getStatus() == PaymentStatus.CAPTURED
        && transactions
            .findByPaymentIdAndType(payment.getId(), TransactionType.REFUND)
            .filter(t -> t.getCompletedAt() == null)
            .isPresent();
  }

  private boolean voidPending(Payment payment) {
    return payment.getStatus() == PaymentStatus.AUTHORIZED
        && transactions
            .findByPaymentIdAndType(payment.getId(), TransactionType.VOID)
            .filter(t -> t.getCompletedAt() == null)
            .isPresent();
  }

  /** Runs `work` in a transaction. */
  private <T> T inTx(TransactionCallback<T> work) {
    var result = tx.execute(work);
    if (result == null) {
      throw new IllegalStateException("A transaction produced no result.");
    }
    return result;
  }

  /** Asks the gateway, and counts what came of it: the payment conversion is read from these. */
  private Result call(String operation, Supplier<Result> request) {
    Result result;
    try {
      result = request.get();
    } catch (RuntimeException e) {
      log.warn("Gateway call failed: {}", e.getClass().getSimpleName());
      result = Result.unknown(e.getClass().getSimpleName());
    }
    meters
        .counter(
            "payment.operations",
            "operation",
            operation,
            "outcome",
            result.outcome().name().toLowerCase(Locale.ROOT))
        .increment();
    return result;
  }

  private Payment find(UUID paymentId) {
    return payments
        .findById(paymentId)
        .orElseThrow(() -> new PaymentException(ErrorCode.NOT_FOUND, "No such payment."));
  }

  private PaymentView view(Payment payment) {
    return PaymentView.of(
        payment, transactions.findByPaymentIdOrderByCreatedAtAscTypeAsc(payment.getId()));
  }

  private static Map<String, Object> sanitize(Map<String, Object> payload) {
    var kept = new java.util.TreeMap<String, Object>();
    payload.forEach(
        (field, value) -> {
          if (STORABLE_FIELDS.contains(field)) {
            kept.put(field, value);
          }
        });
    return kept;
  }

  private String toJson(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
