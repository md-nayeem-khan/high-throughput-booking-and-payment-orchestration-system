package com.booking.orchestration.booking.payment;

import java.net.http.HttpClient;
import java.util.List;
import java.util.UUID;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

/** The Payment Service's internal API (not routed by the gateway). */
@Component
class HttpPaymentClient implements PaymentClient {

  private static final String CAPTURED = "CAPTURED";
  private static final String REFUNDED = "REFUNDED";
  private static final ParameterizedTypeReference<List<PaymentResponse>> PAYMENTS =
      new ParameterizedTypeReference<>() {};

  private record PaymentResponse(UUID paymentId, String status) {}

  private final RestClient http;

  HttpPaymentClient(RestClient.Builder builder, BookingProperties properties) {
    var payment = properties.payment();
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(payment.timeout())
                .build());
    factory.setReadTimeout(payment.timeout());
    this.http = builder.baseUrl(payment.baseUrl().toString()).requestFactory(factory).build();
  }

  @Override
  public Refund refund(UUID bookingId) {
    try {
      var payments =
          http.get()
              .uri(uri -> uri.path("/api/v1/payments").queryParam("bookingId", bookingId).build())
              .retrieve()
              .body(PAYMENTS);
      if (payments == null) {
        throw unavailable(null);
      }
      if (payments.stream().anyMatch(p -> REFUNDED.equals(p.status()))) {
        return Refund.REFUNDED;
      }
      var captured =
          payments.stream()
              .filter(p -> CAPTURED.equals(p.status()))
              .findFirst()
              .orElseThrow(
                  () ->
                      new BookingException(
                          ErrorCode.INVALID_STATE, "The booking has no captured payment."));
      var result =
          http.post()
              .uri("/api/v1/payments/{id}/refund", captured.paymentId())
              // One refund per booking, however often support asks
              .header("Idempotency-Key", "booking-refund-" + bookingId)
              .retrieve()
              .body(PaymentResponse.class);
      return result != null && REFUNDED.equals(result.status()) ? Refund.REFUNDED : Refund.PENDING;
    } catch (RestClientException e) {
      throw unavailable(e);
    }
  }

  private static BookingException unavailable(Throwable cause) {
    return new BookingException(
        ErrorCode.SERVICE_UNAVAILABLE, "Payments are unavailable; try again.", cause);
  }
}
