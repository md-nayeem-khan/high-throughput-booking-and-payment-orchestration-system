package com.booking.orchestration.common.resilience;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Repeats a method, up to 3 times with growing and randomized pauses, when the database fails in a
 * way that may pass: a deadlock, a lock or query timeout, a lost connection. Put it on a method
 * that starts its own transaction; a method already inside one is not repeated, because the
 * transaction is spoiled. The method must be safe to run again after such a failure.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface DatabaseRetry {}
