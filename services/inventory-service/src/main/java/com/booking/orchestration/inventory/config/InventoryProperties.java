package com.booking.orchestration.inventory.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param holdTtl how long a hold lasts, which is also the time a customer has to pay
 */
@ConfigurationProperties("inventory")
public record InventoryProperties(@DefaultValue("10m") Duration holdTtl) {}
