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

import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationRepository;
import com.booking.orchestration.notification.domain.NotificationType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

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
  private final ObjectMapper json;
  private final Clock clock;

  /**
   * @return the notifications to deliver; none for an event seen before or one nobody is told about
   * @throws IllegalArgumentException when the event is unreadable or of a type nobody handles
   */
  @Transactional
  public List<UUID> accept(String payload) {
    var event = parse(payload);
    var eventId = UUID.fromString(required(event, "eventId"));
    var type =
        NotificationType.forEvent(required(event, "eventType"))
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Unknown event type " + event.path("eventType").asText()));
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
    var userId = required(event, "userId");
    var bookingId = UUID.fromString(required(event, "bookingId"));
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

  private static List<Target> targets(JsonNode event) {
    var targets = new ArrayList<Target>();
    var email = event.path("email").asText("");
    if (!email.isBlank()) {
      targets.add(new Target(Channel.EMAIL, email));
    }
    var phone = event.path("phone").asText("");
    if (!phone.isBlank()) {
      targets.add(new Target(Channel.SMS, phone));
    }
    return targets;
  }

  /** What the templates are filled with; the contact details are not kept in it. */
  private static Map<String, Object> variables(JsonNode event) {
    var variables = new LinkedHashMap<String, Object>();
    for (var field : List.of("userId", "bookingId", "itemId", "quantity", "currency", "reason")) {
      if (event.hasNonNull(field)) {
        variables.put(field, event.get(field).asText());
      }
    }
    if (event.hasNonNull("amountMinor")) {
      var minor = event.get("amountMinor").asLong();
      variables.put("amount", String.format("%d.%02d", minor / 100, Math.abs(minor % 100)));
    }
    return variables;
  }

  private JsonNode parse(String payload) {
    try {
      return json.readTree(payload);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("The event is not JSON", e);
    }
  }

  private static String required(JsonNode event, String field) {
    var value = event.path(field).asText("");
    if (value.isBlank()) {
      throw new IllegalArgumentException("The event has no " + field);
    }
    return value;
  }
}
