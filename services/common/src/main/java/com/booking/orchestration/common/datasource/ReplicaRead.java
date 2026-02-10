package com.booking.orchestration.common.datasource;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.transaction.annotation.Transactional;

/**
 * Runs the method in a read-only transaction that a read replica may serve. Only methods marked so
 * ever read from a replica: a read-only transaction alone (every Spring Data {@code find}) stays on
 * the primary, because code that reads what it has just written expects to find it.
 *
 * <p>A replica serves the read only if it is less than {@code max-lag} behind the primary and, when
 * the caller wrote recently, has replayed that write (read-your-writes). Otherwise the primary
 * does. Changes made by others (a saga, another user) may show up to {@code max-lag} late. Inside a
 * read-write transaction the method joins it, on the primary.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Transactional(readOnly = true)
public @interface ReplicaRead {

  /**
   * Whether the read must see the caller's own recent writes. False for reads of data older than
   * {@code max-lag} (a job that looks at what changed minutes ago): any replica within the limit
   * serves them, however recently the caller wrote.
   */
  boolean ownWrites() default true;
}
