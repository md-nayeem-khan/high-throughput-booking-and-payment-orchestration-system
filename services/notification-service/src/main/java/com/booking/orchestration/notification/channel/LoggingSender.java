package com.booking.orchestration.notification.channel;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.booking.orchestration.notification.domain.Channel;

import lombok.extern.slf4j.Slf4j;

/**
 * Stands in for a provider until keys are configured: it writes the delivery to the log, without
 * the body (which may hold personal data).
 */
@Slf4j
public abstract class LoggingSender implements ChannelSender {

  private final Channel channel;

  LoggingSender(Channel channel) {
    this.channel = channel;
  }

  @Override
  public Channel channel() {
    return channel;
  }

  @Override
  public String provider() {
    return "log";
  }

  @Override
  public String send(String recipient, String subject, String body) {
    log.info("[{}] message delivered to the log, {} characters", channel, body.length());
    return "log-" + java.util.UUID.randomUUID();
  }

  @Component
  @ConditionalOnProperty(
      name = "notification.email.provider",
      havingValue = "log",
      matchIfMissing = true)
  static class Email extends LoggingSender {
    Email() {
      super(Channel.EMAIL);
    }
  }

  @Component
  @ConditionalOnProperty(
      name = "notification.sms.provider",
      havingValue = "log",
      matchIfMissing = true)
  static class Sms extends LoggingSender {
    Sms() {
      super(Channel.SMS);
    }
  }
}
