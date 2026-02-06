package com.booking.orchestration.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

class CardDisplayTest {

  @Test
  void takesBrandAndLastFourFromTheProvidersAnswer() {
    assertThat(CardDisplay.from(Map.of("card", Map.of("brand", "Visa", "last4", "4242"))))
        .contains(new CardDisplay("visa", "4242"));
    assertThat(
            CardDisplay.from(Map.of("card", Map.of("brand", "American Express", "last4", "0005"))))
        .contains(new CardDisplay("american_express", "0005"));
  }

  @Test
  void neverKeepsMoreThanFourDigits() {
    assertThat(CardDisplay.from(Map.of("card", Map.of("last4", "4111111111111111")))).isEmpty();
    assertThat(CardDisplay.from(Map.of("card", Map.of("last4", "42a2")))).isEmpty();
    assertThat(CardDisplay.from(Map.of("card", Map.of("last4", 4242)))).isEmpty();
    assertThatThrownBy(() -> new CardDisplay("visa", "411111"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void dropsAnOddBrandButKeepsTheDigits() {
    assertThat(CardDisplay.from(Map.of("card", Map.of("brand", "<script>", "last4", "4242"))))
        .contains(new CardDisplay(null, "4242"));
    assertThat(CardDisplay.from(Map.of("card", Map.of("last4", "4242"))))
        .contains(new CardDisplay(null, "4242"));
    assertThatThrownBy(() -> new CardDisplay("Visa!", "4242"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void isEmptyWhenTheAnswerNamesNoCard() {
    var noCard = new HashMap<String, Object>();
    noCard.put("card", "4242");
    assertThat(CardDisplay.from(null)).isEmpty();
    assertThat(CardDisplay.from(Map.of())).isEmpty();
    assertThat(CardDisplay.from(noCard)).isEmpty();
  }
}
