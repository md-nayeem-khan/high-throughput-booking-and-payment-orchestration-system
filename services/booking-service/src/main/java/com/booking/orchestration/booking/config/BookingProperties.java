package com.booking.orchestration.booking.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("booking")
public record BookingProperties(HoldLimit holdLimit, Inventory inventory) {

  public record HoldLimit(@DefaultValue("3") int perUser, @DefaultValue("1") int perItem) {}

  public record Inventory(URI baseUrl, @DefaultValue("2s") Duration timeout) {}
}
