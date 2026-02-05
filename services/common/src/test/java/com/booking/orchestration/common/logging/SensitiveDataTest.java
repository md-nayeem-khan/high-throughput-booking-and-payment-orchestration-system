package com.booking.orchestration.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SensitiveDataTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "mail alice.smith+x@mail.example.co.uk now | mail ***@mail.example.co.uk now",
        "to bob@example.com. | to ***@example.com.",
        // Not addresses: no dot in the domain, or nothing after it
        "user@localhost and a@b. | user@localhost and a@b.",
        "card 4111111111111111 | card ****1111",
        "card 4111-1111-1111-1111 ok | card ****1111 ok",
        "amex 3782 822463 10005 | amex ****0005",
        "phone +1 (415) 555-2671 | phone +***71",
        "phone +8801712345678. | phone +***78.",
        // Left alone: not a card (Luhn fails), ids, timestamps and numbers without +
        "order 1234567890123456 | order 1234567890123456",
        "id 3f2b8c1e-4d5a-4b6c-9e7f-1a2b3c4d5e6f | id 3f2b8c1e-4d5a-4b6c-9e7f-1a2b3c4d5e6f",
        "at 2026-12-25T07:37:15.604+06:00 | at 2026-12-25T07:37:15.604+06:00",
        "count 015551234567 | count 015551234567",
        "nothing here | nothing here"
      })
  void masksWhatMustNotBeLogged(String text, String expected) {
    assertThat(SensitiveData.mask(text)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"4111111111111111, true", "4111111111111112, false", "79927398713, true"})
  void checksLuhn(String digits, boolean valid) {
    assertThat(SensitiveData.luhn(digits)).isEqualTo(valid);
  }
}
