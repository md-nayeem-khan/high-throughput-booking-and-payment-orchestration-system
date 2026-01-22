package com.booking.orchestration.notification.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationLog;
import com.booking.orchestration.notification.domain.NotificationLogRepository;
import com.booking.orchestration.notification.domain.NotificationRepository;
import com.booking.orchestration.notification.domain.NotificationType;

class NotificationControllerTest {

  private final NotificationRepository notifications = mock(NotificationRepository.class);
  private final NotificationLogRepository attempts = mock(NotificationLogRepository.class);
  private final MockMvc http =
      MockMvcBuilders.standaloneSetup(new NotificationController(notifications, attempts)).build();

  private static Notification notification(String recipient) {
    return Notification.pending(
        UUID.randomUUID(),
        "u1",
        UUID.randomUUID(),
        NotificationType.BOOKING_CONFIRMED,
        Channel.EMAIL,
        recipient,
        Map.of(),
        Instant.parse("2026-01-01T00:00:00Z"));
  }

  @Test
  void showsAUsersHistoryWithMaskedRecipientsAndAttempts() throws Exception {
    var n = notification("u1@example.com");
    when(notifications.findByUserIdOrderByCreatedAtDesc(eq("u1"), any())).thenReturn(List.of(n));
    when(attempts.findByNotificationIdOrderByAttemptAsc(n.getId()))
        .thenReturn(
            List.of(NotificationLog.attempt(n.getId(), 1, "sendgrid", "m-1", null, Instant.now())));

    http.perform(get("/api/v1/notifications").param("userId", "u1").param("limit", "500"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].recipient").value("****.com"))
        .andExpect(jsonPath("$[0].type").value("BOOKING_CONFIRMED"))
        .andExpect(jsonPath("$[0].attempts[0].outcome").value("SUCCESS"))
        .andExpect(jsonPath("$[0].attempts[0].provider").value("sendgrid"));
    verify(notifications).findByUserIdOrderByCreatedAtDesc("u1", PageRequest.of(0, 100));
  }

  @Test
  void showsABookingsHistory() throws Exception {
    var bookingId = UUID.randomUUID();
    when(notifications.findByBookingIdOrderByCreatedAtDesc(bookingId))
        .thenReturn(List.of(notification("abc")));

    http.perform(get("/api/v1/notifications").param("bookingId", bookingId.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].recipient").value("****"));
  }

  @Test
  void wantsExactlyOneOfUserAndBooking() throws Exception {
    http.perform(get("/api/v1/notifications")).andExpect(status().isBadRequest());
    http.perform(
            get("/api/v1/notifications")
                .param("userId", "u1")
                .param("bookingId", UUID.randomUUID().toString()))
        .andExpect(status().isBadRequest());
    assertThat(NotificationController.mask("12345")).isEqualTo("****2345");
  }
}
