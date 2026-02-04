package com.booking.orchestration.apigateway.filter;

import java.util.Optional;

import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.booking.orchestration.apigateway.config.GatewayProperties;
import com.booking.orchestration.apigateway.ratelimit.RateLimitGuard;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Limits each authenticated caller, identified by the token's subject. A partner books for many
 * users, so it has a limit of its own.
 */
@Component
@Order(FilterOrder.USER_RATE_LIMIT)
@RequiredArgsConstructor
class UserRateLimitFilter implements WebFilter {

  private static final String PARTNER = "ROLE_PARTNER";

  private final RateLimitGuard guard;
  private final GatewayProperties properties;

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    var limits = properties.rateLimits();
    return exchange
        .getPrincipal()
        .filter(Authentication.class::isInstance)
        .map(principal -> Optional.of((Authentication) principal))
        // Webhooks, sign-in and the management port have no caller
        .defaultIfEmpty(Optional.empty())
        .flatMap(
            caller -> {
              if (caller.isEmpty()) {
                return chain.filter(exchange);
              }
              var name = caller.get().getName();
              return isPartner(caller.get())
                  ? guard.filter(exchange, chain, "partner", name, limits.partner())
                  : guard.filter(exchange, chain, "user", name, limits.user());
            });
  }

  private static boolean isPartner(Authentication caller) {
    return caller.getAuthorities().stream().anyMatch(a -> PARTNER.equals(a.getAuthority()));
  }
}
