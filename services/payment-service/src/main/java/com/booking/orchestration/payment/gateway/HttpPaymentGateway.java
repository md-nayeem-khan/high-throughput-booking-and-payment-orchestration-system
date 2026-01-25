package com.booking.orchestration.payment.gateway;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Talks to a provider over a JSON API: `POST /v1/authorizations`, `/v1/captures`, `/v1/voids`,
 * `/v1/refunds` and `GET /v1/payments/{reference}`, each with the idempotency key in the
 * `Idempotency-Key` header. The provider is not chosen yet, so the wire format is neutral; an
 * adapter for Stripe or Braintree replaces only this class.
 *
 * <p>A 2xx answer is APPROVED (or DECLINED when it says so), a 402 or 422 is a decline, and
 * anything else (5xx, 429, no answer) is thrown, which the resilience decorator retries and counts.
 */
@Component("providerGateway")
@ConditionalOnProperty(name = "payment.gateway.mode", havingValue = "http")
class HttpPaymentGateway implements PaymentGateway {

  private static final ParameterizedTypeReference<Map<String, Object>> BODY =
      new ParameterizedTypeReference<>() {};
  private static final Duration TOLERANCE = Duration.ofMinutes(5);

  private final RestClient client;
  private final GatewayProperties properties;
  private final Clock clock;

  HttpPaymentGateway(GatewayProperties properties, Clock clock) {
    this.properties = properties;
    this.clock = clock;
    var http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(properties.timeout())
            .build();
    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(properties.timeout());
    this.client =
        RestClient.builder()
            .baseUrl(properties.baseUrl())
            .requestFactory(factory)
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey())
            .build();
  }

  @Override
  public Result authorize(String idempotencyKey, String token, long amountMinor, String currency) {
    var body = new LinkedHashMap<String, Object>();
    body.put("token", token);
    body.put("amountMinor", amountMinor);
    body.put("currency", currency);
    return post("/v1/authorizations", idempotencyKey, body);
  }

  @Override
  public Result capture(
      String idempotencyKey, String reference, long amountMinor, String currency) {
    return post(
        "/v1/captures",
        idempotencyKey,
        Map.of("reference", reference, "amountMinor", amountMinor, "currency", currency));
  }

  @Override
  public Result voidAuthorization(String idempotencyKey, String reference) {
    return post("/v1/voids", idempotencyKey, Map.of("reference", reference));
  }

  @Override
  public Result refund(String idempotencyKey, String reference, long amountMinor, String currency) {
    return post(
        "/v1/refunds",
        idempotencyKey,
        Map.of("reference", reference, "amountMinor", amountMinor, "currency", currency));
  }

  @Override
  public Result status(String reference) {
    try {
      var answer = client.get().uri("/v1/payments/{reference}", reference).retrieve().body(BODY);
      return toResult(answer);
    } catch (HttpStatusCodeException e) {
      return fromError(e);
    }
  }

  /** Any HTTP answer, even a refusal of the request, shows that the provider is there. */
  @Override
  public boolean reachable() {
    try {
      return Boolean.TRUE.equals(client.head().uri("/").exchange((request, response) -> true));
    } catch (RestClientException e) {
      return false;
    }
  }

  @Override
  public boolean verifyWebhook(String rawBody, String signatureHeader) {
    return WebhookSignature.verify(
        properties.webhookSecret(), rawBody, signatureHeader, clock.instant(), TOLERANCE);
  }

  private Result post(String path, String idempotencyKey, Map<String, Object> body) {
    try {
      var answer =
          client
              .post()
              .uri(path)
              .header("Idempotency-Key", idempotencyKey)
              .contentType(MediaType.APPLICATION_JSON)
              .body(body)
              .retrieve()
              .body(BODY);
      return toResult(answer);
    } catch (HttpStatusCodeException e) {
      return fromError(e);
    }
  }

  private static Result toResult(Map<String, Object> answer) {
    if (answer == null) {
      return Result.unknown("empty response");
    }
    var status = String.valueOf(answer.get("status"));
    var reference = answer.get("reference") == null ? null : answer.get("reference").toString();
    return switch (status) {
      case "approved", "succeeded", "voided", "captured", "refunded" ->
          new Result(Outcome.APPROVED, reference, answer);
      case "declined" -> new Result(Outcome.DECLINED, null, answer);
      default -> Result.unknown("status " + status);
    };
  }

  /** 402 and 422 are the gateway's answer; everything else is a failure of the call. */
  private static Result fromError(HttpStatusCodeException e) {
    var code = e.getStatusCode().value();
    if (code == 402 || code == 422) {
      return new Result(Outcome.DECLINED, null, Map.of("status", "declined", "code", code));
    }
    throw e;
  }
}
