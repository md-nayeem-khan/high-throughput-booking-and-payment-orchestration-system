package com.booking.orchestration.orchestration.saga;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.crypto.FieldCipher;
import com.booking.orchestration.common.events.EventOutbox;
import com.booking.orchestration.common.events.EventTopics;
import com.booking.orchestration.events.NotificationRequested;
import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaStep;
import com.booking.orchestration.orchestration.domain.SagaStepRepository;
import com.booking.orchestration.orchestration.domain.StepStatus;

import lombok.RequiredArgsConstructor;

/**
 * The last step of the saga: tell the Notification Service. The event goes to the outbox in the
 * transaction that finishes the saga, so it is sent if and only if the saga finished that way. Call
 * these inside that transaction.
 */
@Component
@RequiredArgsConstructor
class SagaEvents {

  private final EventOutbox outbox;
  private final SagaStepRepository steps;
  private final FieldCipher cipher;

  void confirmed(SagaInstance saga, Instant now) {
    publish(saga, "BookingConfirmed", null, now);
  }

  void cancelled(SagaInstance saga, Instant now) {
    publish(saga, "BookingCancelled", saga.getFailureReason(), now);
  }

  void paymentFailed(SagaInstance saga, String reason, Instant now) {
    publish(saga, "PaymentFailed", reason, now);
  }

  private void publish(SagaInstance saga, String type, String reason, Instant now) {
    var eventId = UUID.randomUUID();
    var event =
        NotificationRequested.newBuilder()
            .setEventId(eventId.toString())
            .setOccurredAt(now)
            .setNotificationType(type)
            .setSagaId(saga.getId().toString())
            .setBookingId(saga.getBookingId().toString())
            .setUserId(saga.text("userId"))
            .setItemId(saga.text("itemId"))
            .setQuantity(number(saga, "quantity", Number::intValue))
            .setAmountMinor(number(saga, "amountMinor", Number::longValue))
            .setCurrency(saga.text("currency"))
            .setEmail(SagaSecrets.open(cipher, saga, "email"))
            .setPhone(SagaSecrets.open(cipher, saga, "phone"))
            .setReason(reason)
            .build();
    outbox.append(
        eventId, EventTopics.NOTIFICATION, "booking", saga.getBookingId().toString(), event);
    // A saga that is undone after it finished tells the user again: that is another attempt
    var number =
        steps
            .findFirstBySagaIdAndStepNameOrderByRetryCountDesc(saga.getId(), SagaSteps.NOTIFY)
            .map(previous -> previous.getRetryCount() + 1)
            .orElse(0);
    var step = SagaStep.issue(saga.getId(), SagaSteps.NOTIFY, number, now);
    step.complete(
        StepStatus.COMPLETED, Map.of("event", type, "eventId", eventId.toString()), null, now);
    steps.save(step);
  }

  private static <T> T number(SagaInstance saga, String field, Function<Number, T> convert) {
    return saga.getPayload().get(field) instanceof Number n ? convert.apply(n) : null;
  }
}
