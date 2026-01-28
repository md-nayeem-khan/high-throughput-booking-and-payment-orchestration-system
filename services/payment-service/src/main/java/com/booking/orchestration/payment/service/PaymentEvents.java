package com.booking.orchestration.payment.service;

import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.booking.orchestration.common.events.EventOutbox;
import com.booking.orchestration.common.events.EventTopics;
import com.booking.orchestration.events.PaymentAuthorized;
import com.booking.orchestration.events.PaymentCaptured;
import com.booking.orchestration.events.PaymentRefunded;
import com.booking.orchestration.payment.domain.Payment;

import lombok.RequiredArgsConstructor;

/**
 * The payment's events. They go to the outbox, so call these inside the transaction that changes
 * the payment. Events are keyed by booking, which keeps the payments of one booking in order.
 */
@Component
@RequiredArgsConstructor
class PaymentEvents {

  private static final String AGGREGATE = "payment";

  private final EventOutbox outbox;
  private final Clock clock;

  void authorized(Payment payment) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.PAYMENT,
        AGGREGATE,
        payment.getBookingId().toString(),
        PaymentAuthorized.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setPaymentId(payment.getId().toString())
            .setBookingId(payment.getBookingId().toString())
            .setUserId(payment.getUserId())
            .setAmountMinor(payment.getAmountMinor())
            .setCurrency(payment.getCurrency())
            .build());
  }

  void captured(Payment payment) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.PAYMENT,
        AGGREGATE,
        payment.getBookingId().toString(),
        PaymentCaptured.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setPaymentId(payment.getId().toString())
            .setBookingId(payment.getBookingId().toString())
            .setUserId(payment.getUserId())
            .setAmountMinor(payment.getAmountMinor())
            .setCurrency(payment.getCurrency())
            .build());
  }

  void refunded(Payment payment) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        EventTopics.PAYMENT,
        AGGREGATE,
        payment.getBookingId().toString(),
        PaymentRefunded.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(clock.instant())
            .setPaymentId(payment.getId().toString())
            .setBookingId(payment.getBookingId().toString())
            .setUserId(payment.getUserId())
            .setAmountMinor(payment.getAmountMinor())
            .setCurrency(payment.getCurrency())
            .build());
  }
}
