package com.booking.orchestration.notification.domain;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import com.booking.orchestration.common.crypto.FieldCipher;

/**
 * Stores a recipient (an email address or a phone number) encrypted with AES-256-GCM. Hibernate
 * gets it from Spring, with the service's key.
 */
@Converter
public class EncryptedRecipient implements AttributeConverter<String, String> {

  private static final String CONTEXT = "notification.recipient";

  private final FieldCipher cipher;

  public EncryptedRecipient(FieldCipher cipher) {
    this.cipher = cipher;
  }

  @Override
  public String convertToDatabaseColumn(String recipient) {
    return cipher.encrypt(recipient, CONTEXT);
  }

  @Override
  public String convertToEntityAttribute(String stored) {
    return cipher.decrypt(stored, CONTEXT);
  }
}
