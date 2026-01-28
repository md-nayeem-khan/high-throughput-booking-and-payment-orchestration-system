package com.booking.orchestration.notification.service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.booking.orchestration.events.NotificationRequested;
import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationRepository;
import com.booking.orchestration.notification.domain.NotificationType;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Turns an event into notifications, once: the event id goes into `processed_events` in the same
 * transaction as the notifications, so a redelivered event finds its id there and does nothing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

  static final String CONSUMER = "notification-service";

  private final NotificationRepository notifications;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  /**
   * @return the notifications to deliver; none for an event seen before or one nobody is told about
   * @throws IllegalArgumentException when the event is unreadable or of a type nobody handles
   */
  @Transactional
  public List<UUID> accept(NotificationRequested event) {
    var eventId = uuid(event.getEventId(), "eventId");
    var type =
        NotificationType.forEvent(event.getNotificationType())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Unknown notification type " + event.getNotificationType()));
    var userId = required(event.getUserId(), "userId");
    var bookingId = uuid(event.getBookingId(), "bookingId");
    var seen =
        jdbc.update(
            "INSERT INTO processed_events (event_id, consumer) VALUES (?, ?) ON CONFLICT DO NOTHING",
            eventId,
            CONSUMER);
    if (seen == 0) {
      log.debug("Event {} was handled before", eventId);
      return List.of();
    }
    var variables = variables(event);
    var created = new ArrayList<UUID>();
    for (var target : targets(event)) {
      var notification =
          Notification.pending(
              eventId,
              userId,
              bookingId,
              type,
              target.channel(),
              target.recipient(),
              variables,
              clock.instant());
      created.add(notifications.save(notification).getId());
    }
    if (created.isEmpty()) {
      log.info("Event {} has no email address or phone number: nobody to tell", eventId);
    }
    return created;
  }

  private record Target(Channel channel, String recipient) {}

  private static List<Target> targets(NotificationRequested event) {
    var targets = new ArrayList<Target>();
    if (event.getEmail() != null && !event.getEmail().isBlank()) {
      targets.add(new Target(Channel.EMAIL, event.getEmail()));
    }
    if (event.getPhone() != null && !event.getPhone().isBlank()) {
      targets.add(new Target(Channel.SMS, event.getPhone()));
    }
    return targets;
  }

  /** What the templates are filled with; the contact details are not kept in it. */
  private static Map<String, Object> variables(NotificationRequested event) {
    var variables = new LinkedHashMap<String, Object>();
    put(variables, "userId", event.getUserId());
    put(variables, "bookingId", event.getBookingId());
    put(variables, "itemId", event.getItemId());
    put(variables, "quantity", event.getQuantity());
    put(variables, "currency", event.getCurrency());
    put(variables, "reason", event.getReason());
    if (event.getAmountMinor() != null) {
      var minor = event.getAmountMinor();
      variables.put("amount", String.format("%d.%02d", minor / 100, Math.abs(minor % 100)));
    }
    return variables;
  }

  private static void put(Map<String, Object> variables, String name, Object value) {
    if (value != null) {
      variables.put(name, value.toString());
    }
  }

  private static UUID uuid(String value, String field) {
    try {
      return UUID.fromString(required(value, field));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("The event has a bad " + field, e);
    }
  }

  private static String required(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("The event has no " + field);
    }
    return value;
  }
}
