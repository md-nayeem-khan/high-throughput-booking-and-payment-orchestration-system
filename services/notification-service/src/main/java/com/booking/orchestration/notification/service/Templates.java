package com.booking.orchestration.notification.service;

import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.NotificationType;

/**
 * The text of each message, by type and channel. A `{{name}}` is replaced by the value of that
 * variable; one that is missing is replaced by nothing. Values are not interpreted, so a value
 * cannot add a variable of its own.
 */
@Component
public class Templates {

  /** A rendered message; an SMS has no subject. */
  public record Message(String subject, String body) {}

  private record Template(String subject, String body) {}

  private static final Pattern VARIABLE = Pattern.compile("\\{\\{(\\w+)}}");

  private static final Map<String, Template> TEMPLATES =
      Map.of(
          key(NotificationType.BOOKING_CONFIRMED, Channel.EMAIL),
          new Template(
              "Your booking {{bookingId}} is confirmed",
              "Hello {{userId}},\n\nYour booking of {{quantity}} x {{itemId}} is confirmed and paid"
                  + " ({{amount}} {{currency}}).\n\nBooking reference: {{bookingId}}"),
          key(NotificationType.BOOKING_CONFIRMED, Channel.SMS),
          new Template(
              null,
              "Booking {{bookingId}} confirmed: {{quantity}} x {{itemId}}, {{amount}} {{currency}}."),
          key(NotificationType.BOOKING_CANCELLED, Channel.EMAIL),
          new Template(
              "Your booking {{bookingId}} was cancelled",
              "Hello {{userId}},\n\nYour booking of {{quantity}} x {{itemId}} was cancelled and"
                  + " you have not been charged.\n\nBooking reference: {{bookingId}}"),
          key(NotificationType.BOOKING_CANCELLED, Channel.SMS),
          new Template(null, "Booking {{bookingId}} was cancelled. You have not been charged."),
          key(NotificationType.PAYMENT_FAILED, Channel.EMAIL),
          new Template(
              "Payment for booking {{bookingId}} failed",
              "Hello {{userId}},\n\nWe could not take the payment of {{amount}} {{currency}} for"
                  + " your booking {{bookingId}}. Your hold stays until it expires: you can try"
                  + " another card."),
          key(NotificationType.PAYMENT_FAILED, Channel.SMS),
          new Template(
              null, "Payment for booking {{bookingId}} failed. You can try another card."));

  public Message render(NotificationType type, Channel channel, Map<String, Object> variables) {
    var template = TEMPLATES.get(key(type, channel));
    if (template == null) {
      throw new IllegalArgumentException("No template for " + type + " by " + channel);
    }
    return new Message(
        template.subject() == null ? null : fill(template.subject(), variables),
        fill(template.body(), variables));
  }

  private static String fill(String text, Map<String, Object> variables) {
    return VARIABLE
        .matcher(text)
        .replaceAll(
            match -> {
              var value = variables.get(match.group(1));
              return java.util.regex.Matcher.quoteReplacement(
                  value == null ? "" : value.toString());
            });
  }

  private static String key(NotificationType type, Channel channel) {
    return type + ":" + channel;
  }
}
