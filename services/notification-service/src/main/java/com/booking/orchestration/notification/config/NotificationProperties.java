package com.booking.orchestration.notification.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param retry delivery attempts and the wait between them
 * @param pendingGrace how long a notification may stay PENDING before the sweep delivers it
 * @param deadLetterTopic where a message that could not be delivered goes
 */
@ConfigurationProperties("notification")
public record NotificationProperties(
    Retry retry,
    Duration pendingGrace,
    String deadLetterTopic,
    SendGrid sendgrid,
    Twilio twilio,
    Duration httpTimeout) {

  public record Retry(int maxAttempts, Duration initialBackoff, double multiplier) {

    public Retry {
      maxAttempts = maxAttempts <= 0 ? 3 : maxAttempts;
      initialBackoff = initialBackoff == null ? Duration.ofSeconds(1) : initialBackoff;
      multiplier = multiplier <= 0 ? 5 : multiplier;
    }
  }

  public record SendGrid(URI baseUrl, String apiKey, String from) {}

  public record Twilio(URI baseUrl, String accountSid, String authToken, String from) {}

  public NotificationProperties {
    retry = retry == null ? new Retry(0, null, 0) : retry;
    pendingGrace = pendingGrace == null ? Duration.ofMinutes(1) : pendingGrace;
    deadLetterTopic = deadLetterTopic == null ? "notifications.DLT" : deadLetterTopic;
    sendgrid =
        sendgrid == null
            ? new SendGrid(URI.create("https://api.sendgrid.com"), null, null)
            : sendgrid;
    twilio =
        twilio == null
            ? new Twilio(URI.create("https://api.twilio.com"), null, null, null)
            : twilio;
    httpTimeout = httpTimeout == null ? Duration.ofSeconds(10) : httpTimeout;
  }
}
