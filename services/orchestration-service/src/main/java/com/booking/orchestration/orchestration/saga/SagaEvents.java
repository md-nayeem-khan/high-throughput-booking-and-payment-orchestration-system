package com.booking.orchestration.orchestration.saga;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaStep;
import com.booking.orchestration.orchestration.domain.SagaStepRepository;
import com.booking.orchestration.orchestration.domain.StepStatus;
import com.booking.orchestration.orchestration.outbox.Outbox;

import lombok.RequiredArgsConstructor;

/**
 * The last step of the saga: tell the Notification Service. The event goes to the outbox in the
 * transaction that finishes the saga, so it is sent if and only if the saga finished that way. Call
 * these inside that transaction.
 */
@Component
@RequiredArgsConstructor
class SagaEvents {

  static final String BOOKING_TOPIC = "booking-events";
  static final String PAYMENT_TOPIC = "payment-events";

  private final Outbox outbox;
  private final SagaStepRepository steps;

  void confirmed(SagaInstance saga, Instant now) {
    publish(saga, "BookingConfirmed", BOOKING_TOPIC, null, now);
  }

  void cancelled(SagaInstance saga, Instant now) {
    publish(saga, "BookingCancelled", BOOKING_TOPIC, saga.getFailureReason(), now);
  }

  void paymentFailed(SagaInstance saga, String reason, Instant now) {
    publish(saga, "PaymentFailed", PAYMENT_TOPIC, reason, now);
  }

  private void publish(SagaInstance saga, String type, String topic, String reason, Instant now) {
    var eventId = UUID.randomUUID();
    var event = new LinkedHashMap<String, Object>();
    event.put("eventId", eventId);
    event.put("eventType", type);
    event.put("sagaId", saga.getId());
    event.put("bookingId", saga.getBookingId());
    event.put("userId", saga.text("userId"));
    event.put("itemId", saga.text("itemId"));
    event.put("quantity", saga.getPayload().get("quantity"));
    event.put("amountMinor", saga.getPayload().get("amountMinor"));
    event.put("currency", saga.text("currency"));
    if (saga.text("email") != null) {
      event.put("email", saga.text("email"));
    }
    if (saga.text("phone") != null) {
      event.put("phone", saga.text("phone"));
    }
    if (reason != null) {
      event.put("reason", reason);
    }
    event.put("occurredAt", now.toString());

    outbox.append(eventId, "booking", saga.getBookingId().toString(), type, topic, event);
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
}
