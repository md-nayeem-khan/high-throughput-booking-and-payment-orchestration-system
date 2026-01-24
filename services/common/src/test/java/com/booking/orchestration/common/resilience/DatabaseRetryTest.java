package com.booking.orchestration.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class DatabaseRetryTest {

  static class Repository {
    final AtomicInteger calls = new AtomicInteger();
    RuntimeException failure;
    int failures;

    @DatabaseRetry
    public String load() {
      if (calls.incrementAndGet() <= failures) {
        throw failure;
      }
      return "loaded";
    }

    public String notAnnotated() {
      calls.incrementAndGet();
      throw failure;
    }
  }

  /** The proxy to call, and the object behind it, which keeps the count. */
  record Fixture(Repository proxy, Repository target) {
    String load() {
      return proxy.load();
    }

    String notAnnotated() {
      return proxy.notAnnotated();
    }

    AtomicInteger calls() {
      return target.calls;
    }
  }

  private Fixture repository(RuntimeException failure, int failures) {
    var target = new Repository();
    target.failure = failure;
    target.failures = failures;
    var factory = new AspectJProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAspect(new DatabaseRetryAspect(PlatformResilience.withDefaults()));
    return new Fixture(factory.getProxy(), target);
  }

  @AfterEach
  void endTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void retriesATransientFailureUntilItPasses() {
    var proxy = repository(new CannotAcquireLockException("deadlock"), 2);

    assertThat(proxy.load()).isEqualTo("loaded");
    assertThat(proxy.calls()).hasValue(3);
  }

  @Test
  void givesUpAfterThreeTries() {
    var proxy = repository(new QueryTimeoutException("slow"), 10);

    assertThatThrownBy(proxy::load).isInstanceOf(QueryTimeoutException.class);
    assertThat(proxy.calls()).hasValue(3);
  }

  @Test
  void retriesLostConnections() {
    assertThat(repository(new CannotCreateTransactionException("no connection"), 1).load())
        .isEqualTo("loaded");
    assertThat(repository(new RecoverableDataAccessException("reconnect"), 1).load())
        .isEqualTo("loaded");
  }

  @Test
  void doesNotRetryWhatARepeatCannotFix() {
    var proxy = repository(new DataIntegrityViolationException("duplicate"), 10);

    assertThatThrownBy(proxy::load).isInstanceOf(DataIntegrityViolationException.class);
    assertThat(proxy.calls()).hasValue(1);
  }

  @Test
  void leavesALostVersionRaceToTheCaller() {
    var proxy = repository(new OptimisticLockingFailureException("stale"), 10);

    assertThatThrownBy(proxy::load).isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(proxy.calls()).hasValue(1);
  }

  @Test
  void doesNotRetryInsideATransaction() {
    var proxy = repository(new CannotAcquireLockException("deadlock"), 10);
    TransactionSynchronizationManager.setActualTransactionActive(true);

    assertThatThrownBy(proxy::load).isInstanceOf(CannotAcquireLockException.class);
    assertThat(proxy.calls()).hasValue(1);
  }

  @Test
  void leavesUnannotatedMethodsAlone() {
    var proxy = repository(new CannotAcquireLockException("deadlock"), 10);

    assertThatThrownBy(proxy::notAnnotated).isInstanceOf(CannotAcquireLockException.class);
    assertThat(proxy.calls()).hasValue(1);
  }

  @Test
  void recognizesTheTransientFailures() {
    assertThat(DatabaseRetryAspect.transientFailure(new DataAccessResourceFailureException("x")))
        .isTrue();
    assertThat(DatabaseRetryAspect.transientFailure(new IllegalStateException("x"))).isFalse();
  }
}
