package com.booking.orchestration.booking.config;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.error.Problems;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Stateless bearer-token security. The gateway checks tokens too; this does not rely on it. */
@Configuration
class SecurityConfig {

  /** The width of the user_id columns. */
  private static final int MAX_SUBJECT_LENGTH = 100;

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper json) throws Exception {
    AuthenticationEntryPoint unauthenticated =
        (request, response, e) -> write(json, request, response);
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
        .exceptionHandling(handling -> handling.authenticationEntryPoint(unauthenticated))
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

  private static void write(
      ObjectMapper json, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    response.setStatus(ErrorCode.UNAUTHENTICATED.getStatus().value());
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    json.writeValue(
        response.getOutputStream(),
        Problems.of(ErrorCode.UNAUTHENTICATED, "A valid bearer token is required.", request));
  }
}
