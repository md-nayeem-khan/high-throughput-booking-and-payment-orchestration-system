package com.booking.orchestration.common.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts single values for storage with AES-256-GCM: personal data (email, phone) and payment
 * tokens, on top of the disk encryption of the database. A value is stored as {@code enc:<key
 * id>:<base64 of IV and ciphertext with tag>}, so keys can be rotated: new values use the active
 * key, older ones are read with the key they name. The context (for example "saga.email") is
 * authenticated with the value, so a value copied into another field does not decrypt.
 *
 * <p>Values without the prefix are returned as they are: rows written before encryption was turned
 * on stay readable.
 */
public final class FieldCipher {

  private static final String PREFIX = "enc:";
  private static final String ALGORITHM = "AES/GCM/NoPadding";
  private static final int KEY_BYTES = 32;
  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final Map<String, SecretKeySpec> keys;
  private final String activeKey;

  /**
   * @param keys the keys by id, each 32 bytes (AES-256)
   * @param activeKey the id of the key new values are encrypted with; null to store new values in
   *     the clear (encryption off)
   */
  public FieldCipher(Map<String, byte[]> keys, String activeKey) {
    if (activeKey != null && !keys.containsKey(activeKey)) {
      throw new IllegalArgumentException("No key with the id " + activeKey);
    }
    var specs = new HashMap<String, SecretKeySpec>();
    keys.forEach(
        (id, key) -> {
          if (key.length != KEY_BYTES) {
            throw new IllegalArgumentException(
                "Key " + id + " has " + key.length + " bytes; AES-256 needs " + KEY_BYTES);
          }
          if (id.contains(":")) {
            throw new IllegalArgumentException("A key id may not contain ':'");
          }
          specs.put(id, new SecretKeySpec(key, "AES"));
        });
    this.keys = Map.copyOf(specs);
    this.activeKey = activeKey;
  }

  /** Stores everything in the clear and reads only values written in the clear. */
  public static FieldCipher disabled() {
    return new FieldCipher(Map.of(), null);
  }

  public boolean enabled() {
    return activeKey != null;
  }

  /** The value as it is stored; null stays null. */
  public String encrypt(String value, String context) {
    if (value == null || !enabled()) {
      return value;
    }
    try {
      var iv = new byte[IV_BYTES];
      RANDOM.nextBytes(iv);
      var cipher = Cipher.getInstance(ALGORITHM);
      cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKey), new GCMParameterSpec(TAG_BITS, iv));
      cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
      var sealed = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
      var out = new byte[IV_BYTES + sealed.length];
      System.arraycopy(iv, 0, out, 0, IV_BYTES);
      System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
      return PREFIX + activeKey + ":" + Base64.getEncoder().encodeToString(out);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Cannot encrypt", e);
    }
  }

  /** The value a stored one stands for; null stays null, a value in the clear is returned. */
  public String decrypt(String stored, String context) {
    if (stored == null || !stored.startsWith(PREFIX)) {
      return stored;
    }
    var separator = stored.indexOf(':', PREFIX.length());
    if (separator < 0) {
      throw new IllegalStateException("A stored value is malformed");
    }
    var id = stored.substring(PREFIX.length(), separator);
    var key = keys.get(id);
    if (key == null) {
      throw new IllegalStateException("No key with the id " + id + " to decrypt a stored value");
    }
    try {
      var in = Base64.getDecoder().decode(stored.substring(separator + 1));
      var cipher = Cipher.getInstance(ALGORITHM);
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
      cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
      return new String(cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES), StandardCharsets.UTF_8);
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("A stored value cannot be decrypted", e);
    }
  }
}
