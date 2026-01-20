package com.booking.orchestration.payment.gateway;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Checks webhook signatures of the form `t=<unix seconds>,v1=<hex HMAC-SHA256>`, where the HMAC is
 * over `<t>.<raw body>`. A timestamp outside the tolerance is refused, so a captured webhook cannot
 * be replayed later.
 */
public final class WebhookSignature {

  private static final String HMAC = "HmacSHA256";

  private WebhookSignature() {}

  public static boolean verify(
      String secret, String rawBody, String header, Instant now, Duration tolerance) {
    if (secret == null || secret.isBlank() || rawBody == null || header == null) {
      return false;
    }
    String timestamp = null;
    String signature = null;
    for (var part : header.split(",")) {
      var pair = part.trim().split("=", 2);
      if (pair.length == 2) {
        if (pair[0].equals("t")) {
          timestamp = pair[1];
        } else if (pair[0].equals("v1")) {
          signature = pair[1];
        }
      }
    }
    if (timestamp == null || signature == null) {
      return false;
    }
    long seconds;
    try {
      seconds = Long.parseLong(timestamp);
    } catch (NumberFormatException e) {
      return false;
    }
    if (Duration.between(Instant.ofEpochSecond(seconds), now).abs().compareTo(tolerance) > 0) {
      return false;
    }
    var expected = sign(secret, timestamp, rawBody);
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
  }

  /** The `v1` value for a body; also what the tests and the gateway's stand-ins use. */
  public static String sign(String secret, String timestamp, String rawBody) {
    try {
      var mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC));
      return HexFormat.of()
          .formatHex(mac.doFinal((timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
