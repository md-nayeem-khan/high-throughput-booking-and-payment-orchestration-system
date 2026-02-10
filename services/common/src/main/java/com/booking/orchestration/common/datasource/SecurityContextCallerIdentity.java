package com.booking.orchestration.common.datasource;

import java.util.Optional;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** The name of the request's authenticated caller; loaded only with Spring Security present. */
final class SecurityContextCallerIdentity implements CallerIdentity {

  @Override
  public Optional<String> current() {
    var authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null
        || !authentication.isAuthenticated()
        || authentication instanceof AnonymousAuthenticationToken) {
      return Optional.empty();
    }
    return Optional.ofNullable(authentication.getName());
  }
}
