package com.booking.orchestration.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class FieldCipherTest {

  private static final byte[] KEY_1 = new byte[32];
  private static final byte[] KEY_2 = "0123456789abcdef0123456789abcdef".getBytes();

  private final FieldCipher cipher = new FieldCipher(Map.of("k1", KEY_1), "k1");

  @Test
  void encryptsSoThatOnlyTheSameContextDecrypts() {
    var stored = cipher.encrypt("alice@example.com", "saga.email");

    assertThat(stored).startsWith("enc:k1:").doesNotContain("alice");
    assertThat(cipher.encrypt("alice@example.com", "saga.email")).isNotEqualTo(stored); // fresh IV
    assertThat(cipher.decrypt(stored, "saga.email")).isEqualTo("alice@example.com");
    assertThatThrownBy(() -> cipher.decrypt(stored, "saga.phone"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void readsOldKeysAndValuesInTheClear() {
    var old = cipher.encrypt("+8801712345678", "c");
    var rotated = new FieldCipher(Map.of("k1", KEY_1, "k2", KEY_2), "k2");

    assertThat(rotated.decrypt(old, "c")).isEqualTo("+8801712345678");
    assertThat(rotated.encrypt("x", "c")).startsWith("enc:k2:");
    assertThat(rotated.decrypt("written before", "c")).isEqualTo("written before");
    assertThat(rotated.decrypt(null, "c")).isNull();
    assertThat(rotated.encrypt(null, "c")).isNull();
  }

  @Test
  void refusesWhatItCannotRead() {
    var other = new FieldCipher(Map.of("k2", KEY_2), "k2");
    var stored = cipher.encrypt("x", "c");

    assertThatThrownBy(() -> other.decrypt(stored, "c")).hasMessageContaining("k1");
    assertThatThrownBy(() -> cipher.decrypt("enc:k1", "c")).hasMessageContaining("malformed");
    assertThatThrownBy(() -> cipher.decrypt("enc:k1:!!!", "c"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void acceptsOnlyAes256Keys() {
    assertThatThrownBy(() -> new FieldCipher(Map.of("k", new byte[16]), "k"))
        .hasMessageContaining("AES-256");
    assertThatThrownBy(() -> new FieldCipher(Map.of("k", KEY_1), "other"))
        .hasMessageContaining("other");
    assertThatThrownBy(() -> new FieldCipher(Map.of("a:b", KEY_1), "a:b"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void isOffWithoutKeys() {
    var off = FieldCipher.disabled();

    assertThat(off.enabled()).isFalse();
    assertThat(off.encrypt("alice@example.com", "c")).isEqualTo("alice@example.com");
  }

  @Test
  void isConfiguredFromProperties() {
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PlatformCryptoAutoConfiguration.class));
    var key = java.util.Base64.getEncoder().encodeToString(KEY_2);

    runner.run(context -> assertThat(context.getBean(FieldCipher.class).enabled()).isFalse());
    runner
        .withPropertyValues("platform.encryption.keys.v1=" + key)
        .run(
            context ->
                assertThat(context.getBean(FieldCipher.class).encrypt("x", "c"))
                    .startsWith("enc:v1:"));
    runner
        .withPropertyValues(
            "platform.encryption.keys.v1=" + key,
            "platform.encryption.keys.v2=" + key,
            "platform.encryption.active-key=v2")
        .run(
            context ->
                assertThat(context.getBean(FieldCipher.class).encrypt("x", "c"))
                    .startsWith("enc:v2:"));
    runner
        .withPropertyValues(
            "platform.encryption.keys.v1=" + key, "platform.encryption.keys.v2=" + key)
        .run(context -> assertThat(context).hasFailed());
  }
}
