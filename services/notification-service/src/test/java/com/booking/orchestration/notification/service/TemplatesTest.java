package com.booking.orchestration.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.NotificationType;

class TemplatesTest {

  private final Templates templates = new Templates();

  @Test
  void fillsTheVariables() {
    var message =
        templates.render(
            NotificationType.BOOKING_CONFIRMED,
            Channel.EMAIL,
            Map.of(
                "bookingId",
                "b-1",
                "userId",
                "u1",
                "quantity",
                "2",
                "itemId",
                "i-9",
                "amount",
                "258.00",
                "currency",
                "USD"));

    assertThat(message.subject()).isEqualTo("Your booking b-1 is confirmed");
    assertThat(message.body()).contains("2 x i-9").contains("258.00 USD");
  }

  @Test
  void aSmsHasNoSubjectAndAMissingVariableIsEmpty() {
    var message = templates.render(NotificationType.PAYMENT_FAILED, Channel.SMS, Map.of());

    assertThat(message.subject()).isNull();
    assertThat(message.body()).isEqualTo("Payment for booking  failed. You can try another card.");
  }

  @Test
  void aValueIsNotInterpretedAsATemplate() {
    var message =
        templates.render(
            NotificationType.BOOKING_CANCELLED,
            Channel.SMS,
            Map.of("bookingId", "{{userId}}$1", "userId", "u1"));

    assertThat(message.body()).contains("{{userId}}$1");
  }
}
