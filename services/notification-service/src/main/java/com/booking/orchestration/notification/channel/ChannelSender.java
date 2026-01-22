package com.booking.orchestration.notification.channel;

import com.booking.orchestration.notification.domain.Channel;

/** A provider that delivers messages on one channel. */
public interface ChannelSender {

  Channel channel();

  /** The provider's name, as the delivery log records it. */
  String provider();

  /**
   * Delivers a message.
   *
   * @param subject the subject of an email; not used by SMS
   * @return the provider's id for the message, if it gave one
   * @throws RuntimeException when the message was not accepted: it may be tried again
   */
  String send(String recipient, String subject, String body);
}
