package com.booking.orchestration.apigateway.filter;

import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.booking.orchestration.apigateway.error.ApiErrorWriter;
import com.booking.orchestration.apigateway.error.ErrorCode;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Rejects mutating calls without an idempotency key. What the key means is up to the services. */
@Component
@Order(FilterOrder.IDEMPOTENCY_KEY)
@RequiredArgsConstructor
class IdempotencyKeyFilter implements WebFilter {

  private static final String HEADER = "Idempotency-Key";
  private static final Set<HttpMethod> MUTATING =
      Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

  private final ApiErrorWriter errors;

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    var request = exchange.getRequest();
    if (!MUTATING.contains(request.getMethod())
        || StringUtils.hasText(request.getHeaders().getFirst(HEADER))) {
      return chain.filter(exchange);
    }
    return WebhookRequests.MATCHER
        .matches(exchange)
        .zipWith(AuthRequests.MATCHER.matches(exchange))
        .flatMap(
            exempt ->
                exempt.getT1().isMatch() || exempt.getT2().isMatch()
                    ? chain.filter(exchange)
                    : errors.write(
                        exchange,
                        ErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                        "Send an Idempotency-Key header with every mutating request."));
  }
}
