package com.booking.orchestration.apigateway.filter;

import java.security.Principal;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.booking.orchestration.apigateway.config.GatewayProperties;
import com.booking.orchestration.apigateway.ratelimit.RateLimitGuard;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Limits each authenticated user, identified by the token's subject. */
@Component
@Order(FilterOrder.USER_RATE_LIMIT)
@RequiredArgsConstructor
class UserRateLimitFilter implements WebFilter {

  private static final String NO_USER = "";

  private final RateLimitGuard guard;
  private final GatewayProperties properties;

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    return exchange
        .getPrincipal()
        .map(Principal::getName)
        .defaultIfEmpty(NO_USER) // webhooks and the management port
        .flatMap(
            user ->
                user.equals(NO_USER)
                    ? chain.filter(exchange)
                    : guard.filter(exchange, chain, "user", user, properties.rateLimits().user()));
  }
}
