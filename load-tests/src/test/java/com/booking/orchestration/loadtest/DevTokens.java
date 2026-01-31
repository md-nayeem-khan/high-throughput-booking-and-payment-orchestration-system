package com.booking.orchestration.loadtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Signs tokens for virtual users with the key of infrastructure/dev/dev-token.sh (RS256), which the
 * services accept under the dev-token profile. Thousands of users need thousands of subjects, and
 * calling the script for each would be slow.
 */
final class DevTokens {

  private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
  private static final byte[] PKCS1_TO_PKCS8_PREFIX = {
    0x30, (byte) 0x82, 0x00, 0x00, 0x02, 0x01, 0x00, 0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48,
    (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00, 0x04, (byte) 0x82, 0x00, 0x00
  };

  private final PrivateKey key;
  private final String issuer = System.getProperty("issuer", "https://idp.local");

  DevTokens() {
    var location = System.getProperty("devKey", "../target/dev-idp/private.pem");
    try {
      this.key = read(Path.of(location));
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalStateException(
          "No dev signing key at " + location + ": run infrastructure/dev/dev-token.sh first, or pass -Dtoken=", e);
    }
  }

  /** A one-hour token of the user. */
  String forUser(String user) {
    var now = System.currentTimeMillis() / 1000;
    var header = URL.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    var claims =
        URL.encodeToString(
            ("{\"iss\":\"%s\",\"sub\":\"%s\",\"roles\":[\"USER\"],\"exp\":%d}")
                .formatted(issuer, user, now + 3600)
                .getBytes(StandardCharsets.UTF_8));
    try {
      var signature = Signature.getInstance("SHA256withRSA");
      signature.initSign(key);
      signature.update((header + "." + claims).getBytes(StandardCharsets.UTF_8));
      return header + "." + claims + "." + URL.encodeToString(signature.sign());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Reads a PEM private key, in the PKCS#8 form of OpenSSL 3 or the PKCS#1 form of OpenSSL 1. */
  private static PrivateKey read(Path pem) throws IOException, GeneralSecurityException {
    var text = Files.readString(pem);
    var pkcs1 = text.contains("BEGIN RSA PRIVATE KEY");
    var der =
        Base64.getMimeDecoder()
            .decode(text.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""));
    if (pkcs1) {
      // Wrap the RSAPrivateKey in a PKCS#8 PrivateKeyInfo
      var wrapped = new byte[PKCS1_TO_PKCS8_PREFIX.length + der.length];
      System.arraycopy(PKCS1_TO_PKCS8_PREFIX, 0, wrapped, 0, PKCS1_TO_PKCS8_PREFIX.length);
      System.arraycopy(der, 0, wrapped, PKCS1_TO_PKCS8_PREFIX.length, der.length);
      var total = wrapped.length - 4;
      wrapped[2] = (byte) (total >> 8);
      wrapped[3] = (byte) total;
      var inner = der.length;
      wrapped[24] = (byte) (inner >> 8);
      wrapped[25] = (byte) inner;
      der = wrapped;
    }
    return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
  }
}
