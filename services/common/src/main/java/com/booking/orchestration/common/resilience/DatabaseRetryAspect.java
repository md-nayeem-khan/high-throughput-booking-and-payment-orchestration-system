package com.booking.orchestration.common.resilience;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.resilience4j.retry.Retry;

/** Implements {@link DatabaseRetry}. It runs outside the transaction, so each try has its own. */
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 200)
public class DatabaseRetryAspect {

  private final Retry retry;

  public DatabaseRetryAspect(PlatformResilience resilience) {
    this.retry =
        resilience.retry(PlatformResilience.DATABASE, DatabaseRetryAspect::transientFailure);
  }

  /** The failures that may pass by themselves. A lost version race is the caller's to handle. */
  static boolean transientFailure(Throwable failure) {
    if (failure instanceof OptimisticLockingFailureException) {
      return false;
    }
    return failure instanceof TransientDataAccessException
        || failure instanceof RecoverableDataAccessException
        || failure instanceof DataAccessResourceFailureException
        || failure instanceof CannotCreateTransactionException;
  }

  @Around("@annotation(com.booking.orchestration.common.resilience.DatabaseRetry)")
  public Object around(ProceedingJoinPoint call) throws Throwable {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return call.proceed();
    }
    return Retry.decorateCheckedSupplier(retry, call::proceed).get();
  }
}
