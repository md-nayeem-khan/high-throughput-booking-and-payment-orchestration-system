package com.booking.orchestration.payment.domain;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What may be shown of the card that paid: its brand and last four digits (PCI-DSS 3.4.1 allows at
 * most the first six and last four). Taken from the provider's answer, `"card": {"brand": "visa",
 * "last4": "4242"}`; anything that is not exactly that shape is ignored, so a full card number can
 * never end up here.
 */
public record CardDisplay(String brand, String last4) {

  private static final Pattern LAST_FOUR = Pattern.compile("\\d{4}");
  private static final Pattern BRAND = Pattern.compile("[a-z_]{1,20}");

  public CardDisplay {
    if (last4 == null || !LAST_FOUR.matcher(last4).matches()) {
      throw new IllegalArgumentException("last4 must be exactly four digits");
    }
    if (brand != null && !BRAND.matcher(brand).matches()) {
      throw new IllegalArgumentException("brand must be a short lower-case name");
    }
  }

  /** The card of a provider's answer, if it names one in the expected shape. */
  public static Optional<CardDisplay> from(Map<String, Object> answer) {
    if (answer == null || !(answer.get("card") instanceof Map<?, ?> card)) {
      return Optional.empty();
    }
    var last4 = card.get("last4") instanceof String s ? s : null;
    if (last4 == null || !LAST_FOUR.matcher(last4).matches()) {
      return Optional.empty();
    }
    var brand =
        card.get("brand") instanceof String s ? s.toLowerCase(Locale.ROOT).replace(' ', '_') : null;
    if (brand != null && !BRAND.matcher(brand).matches()) {
      brand = null;
    }
    return Optional.of(new CardDisplay(brand, last4));
  }
}
