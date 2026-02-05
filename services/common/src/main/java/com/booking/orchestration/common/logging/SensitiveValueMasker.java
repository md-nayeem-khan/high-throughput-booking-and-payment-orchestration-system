package com.booking.orchestration.common.logging;

import java.util.Set;

import com.fasterxml.jackson.core.JsonStreamContext;

import net.logstash.logback.mask.ValueMasker;

/**
 * Masks every string value of a JSON log line, the message and structured arguments alike. Values
 * of fields that are personal data by their name are masked whole.
 */
public class SensitiveValueMasker implements ValueMasker {

  private static final Set<String> SECRET_FIELDS =
      Set.of("email", "phone", "recipient", "paymentToken", "cardNumber", "pan", "cvv", "password");

  @Override
  public Object mask(JsonStreamContext context, Object value) {
    if (!(value instanceof CharSequence text)) {
      return null; // not masked
    }
    var field = context.getCurrentName();
    if (field != null && SECRET_FIELDS.contains(field)) {
      return "****";
    }
    var masked = SensitiveData.mask(text.toString());
    return masked.contentEquals(text) ? null : masked;
  }
}
