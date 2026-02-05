package com.booking.orchestration.orchestration.saga;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.common.crypto.FieldCipher;
import com.booking.orchestration.orchestration.config.SagaProperties;
import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaInstanceRepository;
import com.booking.orchestration.orchestration.domain.SagaStatus;
import com.booking.orchestration.orchestration.domain.SagaStep;
import com.booking.orchestration.orchestration.domain.SagaStepRepository;
import com.booking.orchestration.orchestration.domain.StepStatus;
import com.booking.orchestration.orchestration.saga.SagaSteps.Kind;
import com.booking.orchestration.orchestration.saga.SagaSteps.Outcome;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the booking-payment saga: authorize, confirm inventory (the pivot), confirm booking,
 * capture, notify. Before the pivot a failure compensates backwards (void, release, expire); after
 * it the saga only goes forward, and asks a person when it cannot.
 *
 * <p>Every status change is saved with the saga's version, so two pods driving the same saga cannot
 * both move it: the second one fails and stops. No remote call runs inside a transaction. A saga
 * that is waiting (a retry with backoff, or a pod that died) is due again at its `nextActionAt`,
 * and {@link SagaRecovery} picks it up from there.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SagaCoordinator {

  /** A bound on the steps one call drives, so that a bug cannot make it loop. */
  private static final int MAX_TRANSITIONS = 16;

  private final SagaInstanceRepository sagas;
  private final SagaStepRepository steps;
  private final SagaSteps participants;
  private final SagaEvents events;
  private final SagaProperties properties;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final SagaMetrics metrics;
  private final FieldCipher cipher;

  /** A saga that was claimed to run one step: its data and the record of the attempt. */
  private record Claim(SagaInstance saga, SagaStatus status, UUID stepId) {}

  /**
   * Starts a saga for a booking. A booking has at most one active saga, so when there is one it is
   * returned instead.
   */
  public SagaInstance start(StartSaga command) {
    var existing =
        sagas.findFirstByBookingIdAndStatusNotIn(
            command.bookingId(),
            List.of(SagaStatus.COMPLETED, SagaStatus.COMPENSATED, SagaStatus.AUTH_FAILED));
    if (existing.isPresent()) {
      return existing.get();
    }
    var payload = new HashMap<String, Object>();
    payload.put("userId", command.userId());
    payload.put("itemId", command.itemId());
    payload.put("quantity", command.quantity());
    payload.put("amountMinor", command.amountMinor());
    payload.put("currency", command.currency());
    // Encrypted at rest; the token is dropped altogether once the payment is authorized
    payload.put("paymentToken", SagaSecrets.seal(cipher, "paymentToken", command.paymentToken()));
    if (command.email() != null) {
      payload.put("email", SagaSecrets.seal(cipher, "email", command.email()));
    }
    if (command.phone() != null) {
      payload.put("phone", SagaSecrets.seal(cipher, "phone", command.phone()));
    }
    try {
      return inTx(
          () ->
              sagas.saveAndFlush(
                  SagaInstance.start(
                      UUID.randomUUID(), command.bookingId(), payload, clock.instant())));
    } catch (DataIntegrityViolationException e) {
      // uq_saga_active_booking: another request started one in between
      return sagas
          .findFirstByBookingIdAndStatusNotIn(
              command.bookingId(),
              List.of(SagaStatus.COMPLETED, SagaStatus.COMPENSATED, SagaStatus.AUTH_FAILED))
          .orElseThrow(() -> e);
    }
  }

  public Optional<SagaInstance> find(UUID sagaId) {
    return sagas.findById(sagaId);
  }

  public List<SagaStep> stepsOf(UUID sagaId) {
    return steps.findBySagaIdOrderByIssuedAtAscRetryCountAsc(sagaId);
  }

  /** The sagas that are due and that nobody is working on. */
  public List<UUID> due(int limit) {
    return sagas
        .findDue(SagaStatus.recoverable(), clock.instant(), PageRequest.of(0, limit))
        .stream()
        .map(SagaInstance::getId)
        .toList();
  }

  /** The unfinished sagas that have not moved for `olderThan`: a pod that stopped left them. */
  public List<UUID> stale(java.time.Duration olderThan, int limit) {
    return sagas
        .findStale(
            SagaStatus.recoverable(), clock.instant().minus(olderThan), PageRequest.of(0, limit))
        .stream()
        .map(SagaInstance::getId)
        .toList();
  }

  /** Lets a saga that waits for a person start over by compensating. */
  public void compensate(UUID sagaId) {
    inTx(
        () -> {
          var saga = sagas.findById(sagaId).orElseThrow();
          if (saga.getStatus() != SagaStatus.MANUAL_REVIEW) {
            throw new IllegalStateException("Only a saga in MANUAL_REVIEW can be compensated.");
          }
          saga.moveTo(SagaStatus.COMPENSATING, clock.instant());
          sagas.save(saga);
          return null;
        });
  }

  /**
   * Drives a saga until it finishes, needs a person, or waits for a retry. Safe to call at any time
   * and from any pod: a saga that is finished, leased by another pod or not due is left alone.
   */
  public void drive(UUID sagaId) {
    for (var i = 0; i < MAX_TRANSITIONS; i++) {
      Optional<Claim> claim;
      try {
        claim = claim(sagaId);
      } catch (OptimisticLockingFailureException e) {
        log.debug("Saga {} is being driven elsewhere", sagaId);
        return;
      }
      if (claim.isEmpty()) {
        return;
      }
      boolean moved;
      try {
        moved = run(claim.get());
      } catch (OptimisticLockingFailureException e) {
        log.debug("Saga {} was moved by another pod", sagaId);
        return;
      }
      if (!moved) {
        return;
      }
      sagas.findById(sagaId).ifPresent(metrics::reached);
    }
  }

  /** Takes the saga for one step: it must be unfinished and due; the step's attempt is recorded. */
  private Optional<Claim> claim(UUID sagaId) {
    return inTx(
        () -> {
          var saga = sagas.findById(sagaId).orElse(null);
          var now = clock.instant();
          if (saga == null
              || saga.getStatus().isFinished()
              || saga.getStatus().needsPerson()
              || saga.getNextActionAt().isAfter(now)) {
            return Optional.empty();
          }
          saga.lease(properties.lease(), now);
          sagas.saveAndFlush(saga);
          var stepId = (UUID) null;
          if (saga.getStatus() != SagaStatus.COMPENSATING
              && saga.getStatus() != SagaStatus.STARTED) {
            stepId = issueStep(sagaId, stepName(saga.getStatus()), saga.getStepAttempts(), now);
          }
          return Optional.of(new Claim(saga, saga.getStatus(), stepId));
        });
  }

  /** Runs the step of the claim and records what came of it. Returns whether the saga moved on. */
  private boolean run(Claim claim) {
    var saga = claim.saga();
    return switch (claim.status()) {
      case STARTED -> apply(claim, Outcome.done(), SagaStatus.AUTHORIZING);
      case AUTHORIZING ->
          apply(claim, participants.authorize(saga), SagaStatus.CONFIRMING_INVENTORY);
      case CONFIRMING_INVENTORY ->
          apply(claim, participants.confirmInventory(saga), SagaStatus.CONFIRMING_BOOKING);
      case CONFIRMING_BOOKING ->
          apply(claim, participants.confirmBooking(saga), SagaStatus.CAPTURING);
      case CAPTURING -> apply(claim, participants.capture(saga), SagaStatus.COMPLETED);
      case COMPENSATING -> compensate(saga);
      default -> false;
    };
  }

  /** Saves the outcome of a forward step: on to `next`, or backwards, or a retry, or a person. */
  private boolean apply(Claim claim, Outcome outcome, SagaStatus next) {
    return inTx(
        () -> {
          var saga = sagas.findById(claim.saga().getId()).orElseThrow();
          if (saga.getStatus() != claim.status()) {
            return false; // another pod moved it while the call was out
          }
          var now = clock.instant();
          recordStep(claim.stepId(), outcome, StepStatus.COMPLETED, now);
          switch (outcome.kind()) {
            case DONE -> {
              if (outcome.paymentId() != null && saga.getPaymentId() == null) {
                saga.assignPayment(outcome.paymentId());
              }
              if (claim.status() == SagaStatus.AUTHORIZING) {
                saga.putPayload("paymentToken", null); // never kept longer than it is needed
              }
              saga.moveTo(next, now);
              if (next == SagaStatus.COMPLETED) {
                events.confirmed(saga, now);
              }
            }
            case DECLINED -> {
              saga.assignPaymentIfKnown(outcome.paymentId());
              saga.putPayload("paymentToken", null);
              saga.moveTo(SagaStatus.AUTH_FAILED, now);
              saga.failWith(outcome.detail());
              events.paymentFailed(saga, outcome.detail(), now);
            }
            case REJECTED -> reject(saga, claim.status(), outcome, now);
            case RETRY -> retry(saga, claim.status(), outcome, now);
          }
          sagas.saveAndFlush(saga);
          return saga.getStatus() != claim.status();
        });
  }

  /** A definite no. */
  private void reject(SagaInstance saga, SagaStatus at, Outcome outcome, Instant now) {
    var reason = outcome.detail();
    switch (at) {
      case AUTHORIZING -> {
        saga.putPayload("paymentToken", null);
        saga.moveTo(SagaStatus.AUTH_FAILED, now);
        saga.failWith(reason);
        events.paymentFailed(saga, reason, now);
      }
      case CONFIRMING_INVENTORY -> {
        // The hold is gone (expired or released): the payment must be given back
        saga.moveTo(SagaStatus.COMPENSATING, now);
        saga.failWith(reason);
      }
      default -> saga.needsReview(reason, now); // after the pivot there is no going back
    }
  }

  /** The participant did not decide: wait and try again, up to a limit. */
  private void retry(SagaInstance saga, SagaStatus at, Outcome outcome, Instant now) {
    if (outcome.paymentId() != null && saga.getPaymentId() == null) {
      saga.assignPayment(outcome.paymentId());
    }
    var attempt = saga.getStepAttempts() + 1;
    var limit = at.isPastPivot() ? properties.maxForwardAttempts() : properties.maxStepAttempts();
    if (attempt < limit) {
      saga.retryAfter(properties.backoff(attempt), outcome.detail(), now);
      return;
    }
    var reason = "gave up after " + attempt + " attempts: " + outcome.detail();
    switch (at) {
      case AUTHORIZING -> {
        if (saga.getPaymentId() != null) {
          // The gateway may still authorize it later: void whatever there is
          saga.moveTo(SagaStatus.COMPENSATING, now);
        } else {
          saga.putPayload("paymentToken", null);
          saga.moveTo(SagaStatus.AUTH_FAILED, now);
          events.paymentFailed(saga, reason, now);
        }
        saga.failWith(reason);
      }
      case CONFIRMING_INVENTORY -> {
        saga.moveTo(SagaStatus.COMPENSATING, now);
        saga.failWith(reason);
      }
      default -> saga.needsReview(reason, now);
    }
  }

  /**
   * Undoes what was done, one compensation at a time, each saved on its own so that a crash resumes
   * where it stopped. Returns whether the saga reached a new state.
   */
  private boolean compensate(SagaInstance saga) {
    var plan = planOf(saga);
    for (var name : plan) {
      if (steps.existsBySagaIdAndStepNameAndStatusIn(
          saga.getId(), name, List.of(StepStatus.COMPENSATED))) {
        continue;
      }
      var attempt = saga.getStepAttempts();
      var stepId = inTx(() -> issueStep(saga.getId(), name, attempt, clock.instant()));
      var outcome = compensation(name, saga);
      var finished = settle(saga.getId(), stepId, name, outcome);
      if (finished != Settled.DONE) {
        return finished == Settled.MOVED;
      }
    }
    return inTx(
        () -> {
          var current = sagas.findById(saga.getId()).orElseThrow();
          if (current.getStatus() != SagaStatus.COMPENSATING) {
            return false;
          }
          var now = clock.instant();
          var reason = current.getFailureReason();
          current.moveTo(SagaStatus.COMPENSATED, now);
          current.failWith(reason);
          events.cancelled(current, now);
          sagas.saveAndFlush(current);
          return true;
        });
  }

  private enum Settled {
    DONE,
    WAITING,
    MOVED
  }

  /** Saves the outcome of one compensation. */
  private Settled settle(UUID sagaId, UUID stepId, String name, Outcome outcome) {
    return inTx(
        () -> {
          var saga = sagas.findById(sagaId).orElseThrow();
          var now = clock.instant();
          var done = outcome.kind() == Kind.DONE || alreadyUndone(name, outcome);
          recordStep(stepId, outcome, done ? StepStatus.COMPENSATED : StepStatus.FAILED, now);
          if (done) {
            sagas.saveAndFlush(saga);
            return Settled.DONE;
          }
          if (outcome.kind() == Kind.RETRY
              && saga.getStepAttempts() + 1 < properties.maxForwardAttempts()) {
            saga.retryAfter(properties.backoff(saga.getStepAttempts() + 1), outcome.detail(), now);
            sagas.saveAndFlush(saga);
            return Settled.WAITING;
          }
          // A "no", or no end to the failures: money or stock is at stake, so a person decides
          saga.needsReview("compensation " + name + " failed: " + outcome.detail(), now);
          sagas.saveAndFlush(saga);
          return Settled.MOVED;
        });
  }

  /** A void of a payment that was never authorized (409) has nothing to undo. */
  private static boolean alreadyUndone(String name, Outcome outcome) {
    return outcome.kind() == Kind.REJECTED
        && Integer.valueOf(409).equals(outcome.reply().get("httpStatus"))
        && name.equals(SagaSteps.VOID);
  }

  private Outcome compensation(String name, SagaInstance saga) {
    return switch (name) {
      case SagaSteps.VOID -> participants.voidPayment(saga);
      case SagaSteps.REFUND -> participants.refund(saga);
      case SagaSteps.RELEASE -> participants.release(saga);
      default -> participants.expire(saga);
    };
  }

  /**
   * What to undo: a captured payment is refunded and nothing else; otherwise void, release, expire.
   */
  private List<String> planOf(SagaInstance saga) {
    var plan = new ArrayList<String>();
    var captured =
        steps.existsBySagaIdAndStepNameAndStatusIn(
            saga.getId(), SagaSteps.CAPTURE, List.of(StepStatus.COMPLETED));
    if (captured) {
      plan.add(SagaSteps.REFUND);
      return plan;
    }
    if (saga.getPaymentId() != null) {
      plan.add(SagaSteps.VOID);
    }
    plan.add(SagaSteps.RELEASE);
    plan.add(SagaSteps.EXPIRE);
    return plan;
  }

  /** The record of an attempt; one that an earlier run left behind is reused, not duplicated. */
  private UUID issueStep(UUID sagaId, String name, int attempt, Instant now) {
    return steps
        .findFirstBySagaIdAndStepNameOrderByRetryCountDesc(sagaId, name)
        .filter(step -> step.getRetryCount() == attempt && step.getStatus() == StepStatus.ISSUED)
        .orElseGet(() -> steps.save(SagaStep.issue(sagaId, name, attempt, now)))
        .getId();
  }

  private void recordStep(UUID stepId, Outcome outcome, StepStatus done, Instant now) {
    if (stepId == null) {
      return;
    }
    var step = steps.findById(stepId).orElseThrow();
    var status =
        outcome.kind() == Kind.DONE || done == StepStatus.COMPENSATED ? done : StepStatus.FAILED;
    step.complete(status, outcome.reply(), outcome.detail(), now);
    steps.save(step);
  }

  static String stepName(SagaStatus status) {
    return switch (status) {
      case AUTHORIZING -> SagaSteps.AUTHORIZE;
      case CONFIRMING_INVENTORY -> SagaSteps.CONFIRM_INVENTORY;
      case CONFIRMING_BOOKING -> SagaSteps.CONFIRM_BOOKING;
      case CAPTURING -> SagaSteps.CAPTURE;
      default -> status.name();
    };
  }

  private <T> T inTx(java.util.function.Supplier<T> work) {
    return tx.execute(status -> work.get());
  }
}
