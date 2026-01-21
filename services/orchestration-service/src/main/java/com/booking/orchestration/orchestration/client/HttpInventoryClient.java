package com.booking.orchestration.orchestration.client;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.orchestration.config.SagaProperties;

@Component
class HttpInventoryClient implements InventoryClient {

  private final RestClient http;

  HttpInventoryClient(RestClient.Builder builder, SagaProperties properties) {
    this.http =
        Participants.restClient(
            builder, properties.services().inventory().toString(), properties.stepTimeout());
  }

  @Override
  public void confirm(String itemId, UUID bookingId) {
    post("/api/v1/inventory/{itemId}/confirm", itemId, Map.of("bookingId", bookingId));
  }

  @Override
  public void release(String itemId, UUID bookingId) {
    post(
        "/api/v1/inventory/{itemId}/release",
        itemId,
        Map.of("bookingId", bookingId, "reason", "COMPENSATION"));
  }

  private void post(String path, String itemId, Map<String, Object> body) {
    Participants.call(
        "Inventory Service",
        () -> http.post().uri(path, itemId).body(body).retrieve().toBodilessEntity());
  }
}
