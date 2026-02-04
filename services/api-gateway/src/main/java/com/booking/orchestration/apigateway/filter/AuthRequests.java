package com.booking.orchestration.apigateway.filter;

import org.springframework.http.HttpMethod;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Sign-in calls: they come before there is a token, need no idempotency key (a repeat only issues
 * another token), and have a small rate limit of their own against password guessing.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class AuthRequests {

  public static final ServerWebExchangeMatcher MATCHER =
      new PathPatternParserServerWebExchangeMatcher("/api/v1/auth/*", HttpMethod.POST);
}
