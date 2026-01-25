package com.booking.orchestration.booking.inventory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.common.resilience.PlatformResilience;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/** Calls the inventory service. The requests are described in docs/api-contract.md. */
@Component
@Profile("!stub-inventory")
class HttpInventoryClient implements InventoryClient {

  private record ReserveRequest(UUID bookingId, int quantity) {}

  private record Money(long amountMinor, String currency) {}

  private record ReserveResponse(Money unitPrice, Instant expiresAt) {}

  private record AvailabilityResponse(int available) {}

  private record ReleaseRequest(UUID bookingId, ReleaseReason reason) {}

  private final RestClient http;
  private final Duration timeout;
  private final CircuitBreaker breaker;
  private final ThreadPoolBulkhead bulkhead;

  HttpInventoryClient(
      RestClient.Builder builder, BookingProperties properties, PlatformResilience resilience) {
    this.timeout = properties.inventory().timeout();
    this.breaker =
        resilience.circuitBreaker(PlatformResilience.INVENTORY, HttpInventoryClient::isAnAnswer);
    this.bulkhead = resilience.bulkhead(PlatformResilience.INVENTORY);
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

  /** A refusal is an answer, and says nothing about whether inventory is well. */
  private static boolean isAnAnswer(Throwable failure) {
    return failure instanceof BookingException refusal
        && refusal.getCode() != ErrorCode.SERVICE_UNAVAILABLE;
  }

  /**
   * Runs a call on the inventory pool (20 threads) behind its circuit breaker. A circuit that is
   * open, or a pool that is full, answers at once instead of piling up callers.
   */
  private <T> T guarded(Supplier<T> call) {
    try {
      return breaker.executeSupplier(
          () ->
              PlatformResilience.onBulkhead(
                  bulkhead, call, timeout.plusSeconds(1), (message, cause) -> unavailable(cause)));
    } catch (CallNotPermittedException | BulkheadFullException e) {
      throw unavailable(e);
    }
  }

  @Override
  public Hold reserve(UUID bookingId, String itemId, int quantity) {
    return guarded(() -> doReserve(bookingId, itemId, quantity));
  }

  @Override
  public Availability availability(String itemId, String authorization) {
    return guarded(() -> doAvailability(itemId, authorization));
  }

  @Override
  public void release(UUID bookingId, String itemId, ReleaseReason reason) {
    guarded(
        () -> {
          doRelease(bookingId, itemId, reason);
          return null;
        });
  }

  private Hold doReserve(UUID bookingId, String itemId, int quantity) {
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

  private Availability doAvailability(String itemId, String authorization) {
    try {
      var request = http.get().uri("/api/v1/inventory/{itemId}", itemId);
      if (authorization != null) {
        request = request.header(HttpHeaders.AUTHORIZATION, authorization);
      }
      var response = request.retrieve().toEntity(AvailabilityResponse.class);
      var body = response.getBody();
      if (body == null) {
        throw unavailable(null);
      }
      return new Availability(body.available(), response.getHeaders().containsKey("X-Cache"));
    } catch (HttpClientErrorException e) {
      if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
        throw new BookingException(ErrorCode.NOT_FOUND, "There is no such item.", e);
      }
      throw unavailable(e);
    } catch (RestClientException e) {
      throw unavailable(e);
    }
  }

  private void doRelease(UUID bookingId, String itemId, ReleaseReason reason) {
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
