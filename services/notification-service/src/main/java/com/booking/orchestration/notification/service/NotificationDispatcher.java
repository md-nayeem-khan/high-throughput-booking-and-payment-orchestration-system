package com.booking.orchestration.notification.service;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.booking.orchestration.common.resilience.PlatformResilience;
import com.booking.orchestration.notification.channel.ChannelSender;
import com.booking.orchestration.notification.config.NotificationProperties;
import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.domain.Notification;
import com.booking.orchestration.notification.domain.NotificationLog;
import com.booking.orchestration.notification.domain.NotificationLogRepository;
import com.booking.orchestration.notification.domain.NotificationRepository;
import com.booking.orchestration.notification.domain.NotificationStatus;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * Delivers a notification: up to `maxAttempts` tries with exponential backoff, each one logged. One
 * that never goes through is FAILED and goes to the dead letter topic, with what is needed to look
 * into it or send it by hand.
 */
@Slf4j
@Service
public class NotificationDispatcher {

  private final NotificationRepository notifications;
  private final NotificationLogRepository attempts;
  private final Map<Channel, ChannelSender> senders;
  private final Templates templates;
  private final KafkaTemplate<String, String> kafka;
  private final NotificationProperties properties;
  private final ObjectMapper json;
  private final Clock clock;
  private final Retry kafkaRetry;

  NotificationDispatcher(
      NotificationRepository notifications,
      NotificationLogRepository attempts,
      List<ChannelSender> senders,
      Templates templates,
      KafkaTemplate<String, String> kafka,
      NotificationProperties properties,
      ObjectMapper json,
      Clock clock,
      PlatformResilience resilience) {
    this.notifications = notifications;
    this.attempts = attempts;
    this.senders =
        senders.stream().collect(Collectors.toMap(ChannelSender::channel, Function.identity()));
    this.templates = templates;
    this.kafka = kafka;
    this.properties = properties;
    this.json = json;
    this.clock = clock;
    this.kafkaRetry = resilience.kafkaRetry();
  }

  /** Delivers a notification that is still PENDING; any other is left as it is. */
  public void deliver(UUID notificationId) {
    var notification = notifications.findById(notificationId).orElse(null);
    if (notification == null || notification.getStatus() != NotificationStatus.PENDING) {
      return;
    }
    var sender = senders.get(notification.getChannel());
    if (sender == null) {
      finish(notification, null, "no provider for " + notification.getChannel());
      return;
    }
    var retry = retryFor(notification, sender);
    try {
      var providerId = Retry.decorateSupplier(retry, () -> attempt(notification, sender)).get();
      finish(notification, providerId, null);
    } catch (RuntimeException e) {
      finish(notification, null, e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  /** One try: its outcome is logged whether it worked or not. */
  private String attempt(Notification notification, ChannelSender sender) {
    var number = attempts.countByNotificationId(notification.getId()) + 1;
    try {
      var message =
          templates.render(
              notification.getType(), notification.getChannel(), notification.getPayload());
      var providerId = sender.send(notification.getRecipient(), message.subject(), message.body());
      attempts.save(
          NotificationLog.attempt(
              notification.getId(), number, sender.provider(), providerId, null, clock.instant()));
      return providerId == null ? "" : providerId;
    } catch (RuntimeException e) {
      attempts.save(
          NotificationLog.attempt(
              notification.getId(),
              number,
              sender.provider(),
              null,
              e.getClass().getSimpleName() + ": " + e.getMessage(),
              clock.instant()));
      throw e;
    }
  }

  private Retry retryFor(Notification notification, ChannelSender sender) {
    var policy = properties.retry();
    return Retry.of(
        "notification-" + sender.provider(),
        RetryConfig.custom()
            .maxAttempts(policy.maxAttempts())
            .intervalFunction(
                IntervalFunction.ofExponentialBackoff(policy.initialBackoff(), policy.multiplier()))
            // A template that is missing will not appear by waiting
            .ignoreExceptions(IllegalArgumentException.class)
            .build());
  }

  private void finish(Notification notification, String providerId, String error) {
    try {
      var current = notifications.findById(notification.getId()).orElseThrow();
      var changed = error == null ? current.sent(clock.instant()) : current.failed(clock.instant());
      if (changed) {
        notifications.saveAndFlush(current);
      }
      if (error != null && changed) {
        deadLetter(current, error);
      }
    } catch (OptimisticLockingFailureException e) {
      log.debug("Notification {} was settled by another instance", notification.getId());
    }
  }

  private void deadLetter(Notification notification, String error) {
    try {
      var record =
          json.writeValueAsString(
              Map.of(
                  "notificationId", notification.getId(),
                  "eventId", notification.getEventId(),
                  "bookingId", notification.getBookingId(),
                  "type", notification.getType(),
                  "channel", notification.getChannel(),
                  "error", error));
      // Up to 5 tries: a record that cannot be dead-lettered is lost to everything but the log
      Retry.decorateCheckedRunnable(
              kafkaRetry,
              () ->
                  kafka
                      .send(properties.deadLetterTopic(), notification.getId().toString(), record)
                      .get(10, TimeUnit.SECONDS))
          .run();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.error(
          "Notification {} failed and was not dead-lettered: interrupted", notification.getId());
    } catch (Throwable e) {
      log.error("Notification {} failed and could not be dead-lettered", notification.getId(), e);
    }
  }
}
