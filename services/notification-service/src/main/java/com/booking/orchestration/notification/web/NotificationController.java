package com.booking.orchestration.notification.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationLog;
import com.booking.orchestration.notification.domain.NotificationLogRepository;
import com.booking.orchestration.notification.domain.NotificationRepository;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/** The history of what was sent. Internal: the gateway does not route it. */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
@Tag(name = "Notifications")
class NotificationController {

  private static final int MAX_PAGE = 100;

  private final NotificationRepository notifications;
  private final NotificationLogRepository attempts;

  record AttemptView(
      int attempt,
      String outcome,
      String provider,
      String providerMessageId,
      String error,
      Instant at) {

    static AttemptView of(NotificationLog log) {
      return new AttemptView(
          log.getAttempt(),
          log.getOutcome(),
          log.getProvider(),
          log.getProviderMessageId(),
          log.getErrorMessage(),
          log.getCreatedAt());
    }
  }

  /** The recipient is shown masked: the history is for support, not for reading contact lists. */
  record NotificationView(
      UUID id,
      UUID eventId,
      UUID bookingId,
      String userId,
      String type,
      String channel,
      String recipient,
      String status,
      Instant createdAt,
      Instant sentAt,
      List<AttemptView> attempts) {}

  @GetMapping
  @Operation(summary = "The notifications of a user or of a booking, newest first")
  @ApiResponse(
      responseCode = "200",
      description = "The notifications, recipients masked, with every delivery attempt")
  @ApiResponse(responseCode = "400", description = "Neither or both of userId and bookingId")
  List<NotificationView> history(
      @RequestParam(name = "userId", required = false) String userId,
      @RequestParam(name = "bookingId", required = false) UUID bookingId,
      @RequestParam(name = "limit", defaultValue = "50") int limit) {
    if ((userId == null) == (bookingId == null)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Give either userId or bookingId.");
    }
    var found =
        userId != null
            ? notifications.findByUserIdOrderByCreatedAtDesc(
                userId, PageRequest.of(0, Math.max(1, Math.min(limit, MAX_PAGE))))
            : notifications.findByBookingIdOrderByCreatedAtDesc(bookingId);
    return found.stream().map(this::view).toList();
  }

  private NotificationView view(Notification n) {
    return new NotificationView(
        n.getId(),
        n.getEventId(),
        n.getBookingId(),
        n.getUserId(),
        n.getType().name(),
        n.getChannel().name(),
        mask(n.getRecipient()),
        n.getStatus().name(),
        n.getCreatedAt(),
        n.getSentAt(),
        attempts.findByNotificationIdOrderByAttemptAsc(n.getId()).stream()
            .map(AttemptView::of)
            .toList());
  }

  static String mask(String recipient) {
    if (recipient.length() <= 4) {
      return "****";
    }
    return "****" + recipient.substring(recipient.length() - 4);
  }
}
