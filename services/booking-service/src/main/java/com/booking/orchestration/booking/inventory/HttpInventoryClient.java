package com.booking.orchestration.booking.inventory;

import java.net.http.HttpClient;
import java.time.Instant;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

/** Calls the inventory service. The requests are described in docs/api-contract.md. */
@Component
@Profile("!stub-inventory")
class HttpInventoryClient implements InventoryClient {

  private record ReserveRequest(UUID bookingId, int quantity) {}

  private record Money(long amountMinor, String currency) {}

  private record ReserveResponse(Money unitPrice, Instant expiresAt) {}

  private record ReleaseRequest(UUID bookingId, ReleaseReason reason) {}

  private final RestClient http;

  HttpInventoryClient(RestClient.Builder builder, BookingProperties properties) {
    var timeout = properties.inventory().timeout();
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build());
    factory.setReadTimeout(timeout);
    this.http =
        builder
            .baseUrl(properties.inventory().baseUrl().toString())
            .requestFactory(factory)
            .build();
  }

  @Override
  public Hold reserve(UUID bookingId, String itemId, int quantity) {
    try {
      var response =
          http.post()
              .uri("/api/v1/inventory/{itemId}/reserve", itemId)
              .body(new ReserveRequest(bookingId, quantity))
              .retrieve()
              .body(ReserveResponse.class);
      if (response == null || response.unitPrice() == null || response.expiresAt() == null) {
        throw unavailable(null);
      }
      return new Hold(
          response.unitPrice().amountMinor(),
          response.unitPrice().currency(),
          response.expiresAt());
    } catch (HttpClientErrorException e) {
      if (e.getStatusCode() == HttpStatus.CONFLICT) {
        throw new BookingException(
            ErrorCode.SOLD_OUT, "Not enough units of the item are available.", e);
      }
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new BookingException(ErrorCode.NOT_FOUND, "There is no such item.", e);
      }
      throw unavailable(e);
    } catch (RestClientException e) {
      throw unavailable(e);
    }
  }

  @Override
  public void release(UUID bookingId, String itemId, ReleaseReason reason) {
    try {
      http.post()
          .uri("/api/v1/inventory/{itemId}/release", itemId)
          .body(new ReleaseRequest(bookingId, reason))
          .retrieve()
          .toBodilessEntity();
    } catch (RestClientException e) {
      throw unavailable(e);
    }
  }

  private static BookingException unavailable(Throwable cause) {
    return new BookingException(
        ErrorCode.SERVICE_UNAVAILABLE, "Inventory is unavailable; try again.", cause);
  }
}
