package com.booking.orchestration.common.idempotency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Makes a controller method run at most once for each user and Idempotency-Key: a repeat of a
 * finished request gets the first response back, from Redis, without running the method.
 *
 * <p>It is a fast layer in front of a service's own durable record, not a replacement for it. A
 * repeat that Redis cannot judge (another request still running, a different request under the same
 * key, Redis down, no key sent) goes on to the method, which decides. Only successful responses are
 * kept; a failure is run again.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Idempotent {

  /** The request header that carries the key. */
  String header() default "Idempotency-Key";
}
