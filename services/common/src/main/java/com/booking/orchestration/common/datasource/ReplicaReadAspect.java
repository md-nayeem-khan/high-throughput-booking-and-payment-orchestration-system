package com.booking.orchestration.common.datasource;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;

import com.booking.orchestration.common.datasource.ReplicaReads.Mode;

/**
 * Marks the thread while a {@link ReplicaRead} method runs. The connection is taken at the first
 * query (LazyConnectionDataSourceProxy), so the order of this aspect and the transaction does not
 * matter. An annotation on the method wins over one on its class.
 */
@Aspect
public class ReplicaReadAspect {

  @Around("@annotation(read)")
  public Object onMethod(ProceedingJoinPoint call, ReplicaRead read) throws Throwable {
    return proceed(call, read);
  }

  @Around(
      "@within(read)" + " && !@annotation(com.booking.orchestration.common.datasource.ReplicaRead)")
  public Object onClass(ProceedingJoinPoint call, ReplicaRead read) throws Throwable {
    return proceed(call, read);
  }

  private static Object proceed(ProceedingJoinPoint call, ReplicaRead read) throws Throwable {
    var before = ReplicaReads.enter(read.ownWrites() ? Mode.OWN_WRITES : Mode.ANY);
    try {
      return call.proceed();
    } finally {
      ReplicaReads.exit(before);
    }
  }
}
