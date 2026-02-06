package com.booking.orchestration.apigateway.config;

import java.time.Duration;

import org.springframework.boot.actuate.autoconfigure.security.reactive.EndpointRequest;
import org.springframework.boot.autoconfigure.security.oauth2.resource.reactive.JwkSetUriReactiveJwtDecoderBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity.CorsSpec;
import org.springframework.security.config.web.server.ServerHttpSecurity.CsrfSpec;
import org.springframework.security.config.web.server.ServerHttpSecurity.FormLoginSpec;
import org.springframework.security.config.web.server.ServerHttpSecurity.HttpBasicSpec;
import org.springframework.security.config.web.server.ServerHttpSecurity.LogoutSpec;
import org.springframework.security.config.web.server.ServerHttpSecurity.RequestCacheSpec;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authorization.ServerAccessDeniedHandler;
import org.springframework.security.web.server.header.ReferrerPolicyServerHttpHeadersWriter.ReferrerPolicy;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;

import com.booking.orchestration.apigateway.error.ApiErrorWriter;
import com.booking.orchestration.apigateway.error.ErrorCode;
import com.booking.orchestration.apigateway.filter.AuthRequests;
import com.booking.orchestration.apigateway.filter.WebhookRequests;

import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;

/**
 * Stateless bearer-token security. Roles come from the token's `roles` claim. The gateway refuses
 * what no role in a token could do here; the services check each request in full.
 */
@Configuration
class SecurityConfig {

  private static final Duration IDENTITY_PROVIDER_TIMEOUT = Duration.ofSeconds(2);

  @Bean
  SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http, ApiErrorWriter errors) {
    ServerAuthenticationEntryPoint unauthenticated =
        (exchange, e) -> {
          var invalidToken = e instanceof OAuth2AuthenticationException;
          exchange
              .getResponse()
              .getHeaders()
              .set(
                  HttpHeaders.WWW_AUTHENTICATE,
                  invalidToken ? "Bearer error=\"invalid_token\"" : "Bearer");
          return errors.write(
              exchange,
              ErrorCode.UNAUTHENTICATED,
              invalidToken
                  ? "The bearer token is invalid or expired."
                  : "A bearer token is required.");
        };

    ServerAccessDeniedHandler forbidden =
        (exchange, e) ->
            errors.write(exchange, ErrorCode.FORBIDDEN, "Your role does not allow this.");

    return http.csrf(CsrfSpec::disable) // no cookies, so nothing to forge
        .cors(CorsSpec::disable) // handled earlier, by CorsConfig
        .httpBasic(HttpBasicSpec::disable)
        .formLogin(FormLoginSpec::disable)
        .logout(LogoutSpec::disable)
        .requestCache(RequestCacheSpec::disable)
        // A JSON API: nothing may be framed, run scripts or load anything; browsers keep to HTTPS
        // (sent on HTTPS requests only). nosniff, no-store caching and DENY framing are defaults.
        .headers(
            headers ->
                headers
                    .contentSecurityPolicy(
                        csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'"))
                    .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                    .permissionsPolicy(
                        permissions ->
                            permissions.policy("camera=(), microphone=(), geolocation=()"))
                    .hsts(
                        hsts ->
                            hsts.maxAge(Duration.ofDays(365))
                                .includeSubdomains(true)
                                .preload(false)))
        .authorizeExchange(
            exchanges ->
                exchanges
                    .matchers(EndpointRequest.toAnyEndpoint()) // only matches the management port
                    .permitAll()
                    .matchers(WebhookRequests.MATCHER) // the payment service verifies their HMAC
                    .permitAll()
                    .matchers(AuthRequests.MATCHER) // sign-in, before there is a token
                    .permitAll()
                    .pathMatchers("/api/v1/admin/**")
                    .hasRole("ADMIN")
                    .pathMatchers(HttpMethod.POST, "/api/v1/bookings/*/refund")
                    .hasAnyRole("SUPPORT", "ADMIN")
                    .anyExchange()
                    .authenticated())
        .exceptionHandling(
            handling ->
                handling.authenticationEntryPoint(unauthenticated).accessDeniedHandler(forbidden))
        .oauth2ResourceServer(
            server ->
                server
                    .authenticationEntryPoint(unauthenticated)
                    .accessDeniedHandler(forbidden)
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(rolesConverter())))
        .build();
  }

  /** `"roles": ["ADMIN"]` in a token grants the role ADMIN. */
  private static ReactiveJwtAuthenticationConverterAdapter rolesConverter() {
    var roles = new JwtGrantedAuthoritiesConverter();
    roles.setAuthoritiesClaimName("roles");
    roles.setAuthorityPrefix("ROLE_");
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(roles);
    return new ReactiveJwtAuthenticationConverterAdapter(converter);
  }

  /** The subject is the user id, for the services and for the per-user rate limit. */
  @Bean
  OAuth2TokenValidator<Jwt> subjectValidator() {
    return new JwtClaimValidator<String>(JwtClaimNames.SUB, StringUtils::hasText);
  }

  @Bean
  JwkSetUriReactiveJwtDecoderBuilderCustomizer jwkSetTimeout() {
    var client =
        HttpClient.create()
            .option(
                ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) IDENTITY_PROVIDER_TIMEOUT.toMillis())
            .responseTimeout(IDENTITY_PROVIDER_TIMEOUT);
    var webClient =
        WebClient.builder().clientConnector(new ReactorClientHttpConnector(client)).build();
    return builder -> builder.webClient(webClient);
  }
}
