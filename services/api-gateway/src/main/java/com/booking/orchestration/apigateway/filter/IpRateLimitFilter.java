package com.booking.orchestration.apigateway.filter;

import java.net.InetAddress;
import java.util.Optional;

import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.booking.orchestration.apigateway.config.GatewayProperties;
import com.booking.orchestration.apigateway.ratelimit.RateLimitGuard;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Limits each client address, with separate buckets for webhooks and for sign-in. */
@Component
@Order(FilterOrder.IP_RATE_LIMIT)
@RequiredArgsConstructor
class IpRateLimitFilter implements WebFilter {

  private final RateLimitGuard guard;
  private final GatewayProperties properties;

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    // The management port shares these filters; probes and scrapes must not depend on Redis
    if (exchange.getRequest().getPath().value().startsWith("/actuator")) {
      return chain.filter(exchange);
    }
    var ip = clientIp(exchange);
    var limits = properties.rateLimits();
    return WebhookRequests.MATCHER
        .matches(exchange)
        .zipWith(AuthRequests.MATCHER.matches(exchange))
        .flatMap(
            matches -> {
              if (matches.getT1().isMatch()) {
                return guard.filter(exchange, chain, "webhook", ip, limits.webhook());
              }
              return matches.getT2().isMatch()
                  ? guard.filter(exchange, chain, "auth", ip, limits.auth())
                  : guard.filter(exchange, chain, "ip", ip, limits.ip());
            });
  }

  private String clientIp(ServerWebExchange exchange) {
    var proxies = properties.trustedProxies();
    var address =
        proxies == 0
            ? exchange.getRequest().getRemoteAddress()
            : XForwardedRemoteAddressResolver.maxTrustedIndex(proxies).resolve(exchange);
    if (address == null) {
      throw new IllegalStateException("The connection has no remote address");
    }
    // The address is null if a forwarded value is no IP address
    return Optional.ofNullable(address.getAddress())
        .map(InetAddress::getHostAddress)
        .orElseGet(address::getHostString);
  }
}
