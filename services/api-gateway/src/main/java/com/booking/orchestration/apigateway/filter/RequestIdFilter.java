package com.booking.orchestration.apigateway.filter;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/** Gives every request an id, taken from the client if usable, and echoes it back. */
@Component
@Order(FilterOrder.REQUEST_ID)
public class RequestIdFilter implements WebFilter {

  public static final String ATTRIBUTE = RequestIdFilter.class.getName();

  private static final String HEADER = "X-Request-Id";

  /** The same id under the name the services log it by (MDC "correlationId"). */
  private static final String CORRELATION_HEADER = "X-Correlation-Id";

  /** Ids end up in logs, so anything else a client sends is replaced. */
  private static final Pattern USABLE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    var sent = exchange.getRequest().getHeaders().getFirst(HEADER);
    var id = sent != null && USABLE.matcher(sent).matches() ? sent : UUID.randomUUID().toString();

    exchange.getAttributes().put(ATTRIBUTE, id);
    var response = exchange.getResponse();
    // Set last, so an id echoed by the service does not appear twice
    response.beforeCommit(
        () ->
            Mono.fromRunnable(
                () -> {
                  response.getHeaders().set(HEADER, id);
                  response.getHeaders().set(CORRELATION_HEADER, id);
                }));
    return chain.filter(
        exchange
            .mutate()
            .request(
                request ->
                    request.headers(
                        h -> {
                          h.set(HEADER, id);
                          h.set(CORRELATION_HEADER, id);
                        }))
            .build());
  }
}
