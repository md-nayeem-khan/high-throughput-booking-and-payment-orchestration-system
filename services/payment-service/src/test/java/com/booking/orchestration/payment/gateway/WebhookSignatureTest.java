package com.booking.orchestration.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

class WebhookSignatureTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final Duration TOLERANCE = Duration.ofMinutes(5);

  private static String header(String secret, Instant at, String body) {
    var t = String.valueOf(at.getEpochSecond());
    return "t=" + t + ",v1=" + WebhookSignature.sign(secret, t, body);
  }

  @Test
  void acceptsAValidSignature() {
    assertThat(WebhookSignature.verify("s3cret", "{}", header("s3cret", NOW, "{}"), NOW, TOLERANCE))
        .isTrue();
  }

  @Test
  void refusesAWrongSecretOrChangedBody() {
    assertThat(WebhookSignature.verify("s3cret", "{}", header("other", NOW, "{}"), NOW, TOLERANCE))
        .isFalse();
    assertThat(
            WebhookSignature.verify(
                "s3cret", "{\"a\":1}", header("s3cret", NOW, "{}"), NOW, TOLERANCE))
        .isFalse();
  }

  @Test
  void refusesAReplayedTimestamp() {
    var old = NOW.minus(Duration.ofHours(1));
    assertThat(WebhookSignature.verify("s3cret", "{}", header("s3cret", old, "{}"), NOW, TOLERANCE))
        .isFalse();
  }

  @Test
  void refusesMalformedOrMissingHeaders() {
    assertThat(WebhookSignature.verify("s3cret", "{}", null, NOW, TOLERANCE)).isFalse();
    assertThat(WebhookSignature.verify("s3cret", "{}", "garbage", NOW, TOLERANCE)).isFalse();
    assertThat(WebhookSignature.verify("s3cret", "{}", "t=abc,v1=00", NOW, TOLERANCE)).isFalse();
    assertThat(WebhookSignature.verify("", "{}", "t=1,v1=00", NOW, TOLERANCE)).isFalse();
  }
}
