package com.booking.orchestration.orchestration.client;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.orchestration.config.SagaProperties;

@Component
class HttpBookingClient implements BookingClient {

  private final RestClient http;

  HttpBookingClient(RestClient.Builder builder, SagaProperties properties) {
    this.http =
        Participants.restClient(
            builder, properties.services().booking().toString(), properties.stepTimeout());
  }

  @Override
  public Optional<Booking> find(UUID bookingId) {
    try {
      return Optional.ofNullable(
          Participants.call(
              "Booking Service",
              () ->
                  http.get()
                      .uri("/api/v1/internal/bookings/{id}", bookingId)
                      .retrieve()
                      .body(Booking.class)));
    } catch (ParticipantRejectedException e) {
      if (e.status() == 404) {
        return Optional.empty();
      }
      throw e;
    }
  }

  @Override
  public void confirm(UUID bookingId) {
    post("/api/v1/internal/bookings/" + bookingId + "/confirm");
  }

  @Override
  public void expire(UUID bookingId) {
    post("/api/v1/internal/bookings/" + bookingId + "/expire");
  }

  private void post(String path) {
    Participants.call("Booking Service", () -> http.post().uri(path).retrieve().toBodilessEntity());
  }
}
