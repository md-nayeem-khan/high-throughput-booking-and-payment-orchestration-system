package com.booking.orchestration.orchestration.saga;

import com.booking.orchestration.common.crypto.FieldCipher;
import com.booking.orchestration.orchestration.domain.SagaInstance;

/**
 * The payload fields that are encrypted at rest (AES-256-GCM): the payment token and the user's
 * email address and phone number. Each is bound to its field name, so one cannot be moved to
 * another.
 */
final class SagaSecrets {

  private SagaSecrets() {}

  static String seal(FieldCipher cipher, String field, String value) {
    return cipher.encrypt(value, "saga." + field);
  }

  static String open(FieldCipher cipher, SagaInstance saga, String field) {
    return cipher.decrypt(saga.text(field), "saga." + field);
  }
}
