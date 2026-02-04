package com.booking.orchestration.booking.web;

import java.util.EnumSet;
import java.util.Set;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

import com.booking.orchestration.booking.service.Caller;
import com.booking.orchestration.booking.service.Caller.Role;

/** Reads the caller from the authenticated request: its subject and its `ROLE_` authorities. */
final class Callers {

  private static final String PREFIX = "ROLE_";

  private Callers() {}

  static Caller of(Authentication authentication) {
    Set<Role> roles = EnumSet.noneOf(Role.class);
    for (GrantedAuthority authority : authentication.getAuthorities()) {
      var name = authority.getAuthority();
      if (name != null && name.startsWith(PREFIX)) {
        for (var role : Role.values()) {
          if (role.name().equals(name.substring(PREFIX.length()))) {
            roles.add(role);
          }
        }
      }
    }
    return new Caller(authentication.getName(), roles);
  }
}
