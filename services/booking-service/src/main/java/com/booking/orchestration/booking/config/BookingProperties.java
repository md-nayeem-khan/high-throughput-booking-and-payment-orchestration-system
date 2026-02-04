package com.booking.orchestration.booking.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("booking")
public record BookingProperties(
    HoldLimit holdLimit, Inventory inventory, @DefaultValue Queue queue, Payment payment) {

  /** Bookings accepted while inventory is down, and for how long they may wait for it. */
  public record Queue(
      @DefaultValue("true") boolean enabled, @DefaultValue("15m") Duration maxWait) {}

  public record HoldLimit(@DefaultValue("3") int perUser, @DefaultValue("1") int perItem) {}

  public record Inventory(URI baseUrl, @DefaultValue("2s") Duration timeout) {}

  /**
   * The Payment Service, for refunds. Its own gateway call may take several attempts of 5 s, so the
   * timeout is long; only support staff wait on it.
   */
  public record Payment(URI baseUrl, @DefaultValue("20s") Duration timeout) {}
}
