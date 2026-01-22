package com.booking.orchestration.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class NotificationTest {

  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private Notification pending() {
    return Notification.pending(
        UUID.randomUUID(),
        "u1",
        UUID.randomUUID(),
        NotificationType.PAYMENT_FAILED,
        Channel.SMS,
        "+1555",
        Map.of("a", "b"),
        NOW);
  }

  @Test
  void aPendingNotificationIsSentOnce() {
    var n = pending();

    assertThat(n.sent(NOW)).isTrue();
    assertThat(n.sent(NOW)).isFalse();
    assertThat(n.failed(NOW)).isFalse();
    assertThat(n.getStatus()).isEqualTo(NotificationStatus.SENT);
    assertThat(n.getSentAt()).isEqualTo(NOW);
    assertThat(n.getPayload()).containsEntry("a", "b");
  }

  @Test
  void aPendingNotificationFailsOnceAndIsNeverSent() {
    var n = pending();

    assertThat(n.failed(NOW)).isTrue();
    assertThat(n.failed(NOW)).isFalse();
    assertThat(n.sent(NOW)).isFalse();
    assertThat(n.getStatus()).isEqualTo(NotificationStatus.FAILED);
    assertThat(n.getSentAt()).isNull();
  }

  @Test
  void mapsEventTypesToNotificationTypes() {
    assertThat(NotificationType.forEvent("BookingConfirmed"))
        .contains(NotificationType.BOOKING_CONFIRMED);
    assertThat(NotificationType.forEvent("BookingCancelled"))
        .contains(NotificationType.BOOKING_CANCELLED);
    assertThat(NotificationType.forEvent("PaymentFailed"))
        .contains(NotificationType.PAYMENT_FAILED);
    assertThat(NotificationType.forEvent("Other")).isEmpty();
  }

  @Test
  void aLogOfAFailureKeepsAtMost1000CharactersOfTheError() {
    var failed =
        NotificationLog.attempt(UUID.randomUUID(), 2, "twilio", null, "e".repeat(1500), NOW);
    var ok = NotificationLog.attempt(UUID.randomUUID(), 1, "twilio", "SM1", null, NOW);

    assertThat(failed.getOutcome()).isEqualTo("FAILED");
    assertThat(failed.getErrorMessage()).hasSize(1000);
    assertThat(ok.getOutcome()).isEqualTo("SUCCESS");
    assertThat(ok.getErrorMessage()).isNull();
  }
}
