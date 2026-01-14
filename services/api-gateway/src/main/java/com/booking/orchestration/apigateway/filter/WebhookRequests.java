package com.booking.orchestration.apigateway.filter;

import org.springframework.http.HttpMethod;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** Calls from the payment provider: no token, no idempotency key, and their own rate limit. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class WebhookRequests {

  public static final ServerWebExchangeMatcher MATCHER =
      new PathPatternParserServerWebExchangeMatcher("/api/v1/payment-webhooks", HttpMethod.POST);
}
