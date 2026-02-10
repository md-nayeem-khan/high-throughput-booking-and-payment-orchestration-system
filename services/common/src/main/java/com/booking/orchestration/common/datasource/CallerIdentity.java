package com.booking.orchestration.common.datasource;

import java.util.Optional;

import org.springframework.util.ClassUtils;

/** Whose writes a read must see: the authenticated caller of the request, if there is one. */
@FunctionalInterface
public interface CallerIdentity {

  Optional<String> current();

  /**
   * The authenticated caller (a JWT's subject) with Spring Security on the class path; else none.
   */
  static CallerIdentity fromSecurityContext() {
    return ClassUtils.isPresent(
            "org.springframework.security.core.context.SecurityContextHolder",
            CallerIdentity.class.getClassLoader())
        ? new SecurityContextCallerIdentity()
        : Optional::empty;
  }
}
