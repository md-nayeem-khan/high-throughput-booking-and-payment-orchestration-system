package com.booking.orchestration.booking.config;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.error.Problems;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Stateless bearer-token security. The gateway checks tokens too; this does not rely on it. What
 * each role may do is declared on the endpoints, with @PreAuthorize.
 */
@Configuration
@EnableMethodSecurity
class SecurityConfig {

  /** The width of the user_id columns. */
  private static final int MAX_SUBJECT_LENGTH = 100;

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper json) throws Exception {
    AuthenticationEntryPoint unauthenticated =
        (request, response, e) -> {
          response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
          write(
              json,
              ErrorCode.UNAUTHENTICATED,
              "A valid bearer token is required.",
              request,
              response);
        };
    AccessDeniedHandler forbidden =
        (request, response, e) ->
            write(json, ErrorCode.FORBIDDEN, "Your role does not allow this.", request, response);
    return http.csrf(AbstractHttpConfigurer::disable) // no cookies, so nothing to forge
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            requests ->
                requests
                    .requestMatchers("/actuator/**", "/v3/api-docs/**", "/swagger-ui/**")
                    .permitAll()
                    .requestMatchers("/api/v1/internal/**") // not routed by the gateway
                    .permitAll()
                    .requestMatchers("/swagger-ui.html", "/error")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .exceptionHandling(
            handling ->
                handling.authenticationEntryPoint(unauthenticated).accessDeniedHandler(forbidden))
        .oauth2ResourceServer(
            server ->
                server.authenticationEntryPoint(unauthenticated).jwt(Customizer.withDefaults()))
        .build();
  }

  /** The subject is the user id. */
  @Bean
  OAuth2TokenValidator<Jwt> subjectValidator() {
    return new JwtClaimValidator<String>(
        JwtClaimNames.SUB,
        sub -> sub != null && !sub.isBlank() && sub.length() <= MAX_SUBJECT_LENGTH);
  }

  /** `"roles": ["SUPPORT"]` in a token grants the role SUPPORT. */
  @Bean
  JwtAuthenticationConverter jwtAuthenticationConverter() {
    var roles = new JwtGrantedAuthoritiesConverter();
    roles.setAuthoritiesClaimName("roles");
    roles.setAuthorityPrefix("ROLE_");
    var converter = new JwtAuthenticationConverter();
    converter.setJwtGrantedAuthoritiesConverter(roles);
    return converter;
  }

  private static void write(
      ObjectMapper json,
      ErrorCode code,
      String detail,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    response.setStatus(code.getStatus().value());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    json.writeValue(response.getOutputStream(), Problems.of(code, detail, request));
  }
}
