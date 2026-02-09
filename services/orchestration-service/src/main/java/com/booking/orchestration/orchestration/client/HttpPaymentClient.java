package com.booking.orchestration.orchestration.client;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.orchestration.config.SagaProperties;

@Component
class HttpPaymentClient implements PaymentClient {

  private static final String KEY = "Idempotency-Key";

  private record AuthorizeRequest(
      UUID bookingId, String userId, long amountMinor, String currency, String paymentToken) {}

  private final RestClient http;

  HttpPaymentClient(RestClient.Builder builder, SagaProperties properties) {
    this.http =
        Participants.restClient(
            builder, properties.services().payment().toString(), properties.stepTimeout());
  }

  @Override
  public List<CapturedPayment> capturedAfter(Duration olderThan, Position after, int limit) {
    var captured =
        Participants.call(
            "Payment Service",
            () ->
                http.get()
                    .uri(
                        uri -> {
                          uri.path("/api/v1/internal/payments/captured")
                              .queryParam("olderThan", olderThan)
                              .queryParam("limit", limit);
                          if (after != null) {
                            uri.queryParam("afterUpdatedAt", after.updatedAt())
                                .queryParam("afterId", after.paymentId());
                          }
                          return uri.build();
                        })
                    .retrieve()
                    .body(CapturedPayment[].class));
    return List.of(Objects.requireNonNullElse(captured, new CapturedPayment[0]));
  }

  @Override
  public Payment authorize(
      String idempotencyKey,
      UUID bookingId,
      String userId,
      long amountMinor,
      String currency,
      String paymentToken) {
    return post(
        "/api/v1/payments",
        idempotencyKey,
        new AuthorizeRequest(bookingId, userId, amountMinor, currency, paymentToken));
  }

  @Override
  public Payment capture(String idempotencyKey, UUID paymentId) {
    return post("/api/v1/payments/" + paymentId + "/capture", idempotencyKey, null);
  }

  @Override
  public Payment voidAuthorization(String idempotencyKey, UUID paymentId) {
    return post("/api/v1/payments/" + paymentId + "/void", idempotencyKey, null);
  }

  @Override
  public Payment refund(String idempotencyKey, UUID paymentId) {
    return post("/api/v1/payments/" + paymentId + "/refund", idempotencyKey, null);
  }

  /** 200, 201 and 202 all carry the payment: a 202 is a payment the gateway has not decided on. */
  private Payment post(String path, String idempotencyKey, Object body) {
    return Participants.call(
        "Payment Service",
        () -> {
          var request = http.post().uri(path).header(KEY, idempotencyKey);
          var response =
              (body == null ? request : request.body(body)).retrieve().body(PaymentBody.class);
          if (response == null || response.paymentId() == null) {
            throw new ParticipantUnavailableException("Payment Service sent no payment", null);
          }
          return new Payment(response.paymentId(), response.status());
        });
  }

  private record PaymentBody(UUID paymentId, String status) {}
}
