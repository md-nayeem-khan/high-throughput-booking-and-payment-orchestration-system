package com.booking.orchestration.common.resilience;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.MDC;

import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadConfig;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.context.ContextSnapshotFactory;

/**
 * The circuit breakers, retries and thread-pool bulkheads of a service. They are created in the
 * registries that Resilience4j publishes to Micrometer, so every one of them shows up in
 * Prometheus.
 */
public class PlatformResilience {

  public static final String INVENTORY = "inventory";
  public static final String DATABASE = "database";
  public static final String KAFKA = "kafka";

  private final ResilienceProperties properties;
  private final CircuitBreakerRegistry breakers;
  private final RetryRegistry retries;
  private final ThreadPoolBulkheadRegistry bulkheads;

  public PlatformResilience(
      ResilienceProperties properties,
      CircuitBreakerRegistry breakers,
      RetryRegistry retries,
      ThreadPoolBulkheadRegistry bulkheads) {
    this.properties = properties;
    this.breakers = breakers;
    this.retries = retries;
    this.bulkheads = bulkheads;
  }

  /**
   * With the default settings and registries of their own: for tests, and for code without Spring.
   */
  public static PlatformResilience withDefaults() {
    return new PlatformResilience(
        new ResilienceProperties(null, null, null),
        CircuitBreakerRegistry.ofDefaults(),
        RetryRegistry.ofDefaults(),
        ThreadPoolBulkheadRegistry.ofDefaults());
  }

  /** The settings of one of the platform's dependencies: inventory, database or kafka. */
  public ResilienceProperties.Dependency settings(String dependency) {
    return switch (dependency) {
      case INVENTORY -> properties.inventory();
      case DATABASE -> properties.database();
      case KAFKA -> properties.kafka();
      default -> throw new IllegalArgumentException("Unknown dependency " + dependency);
    };
  }

  /**
   * A circuit breaker that opens at the dependency's failure rate.
   *
   * @param ignored failures that say nothing about the dependency's health, such as a refusal that
   *     is a business answer; null to count every failure
   */
  public CircuitBreaker circuitBreaker(String dependency, Predicate<Throwable> ignored) {
    var settings = settings(dependency);
    var config =
        CircuitBreakerConfig.custom()
            .failureRateThreshold(settings.failureRateThreshold())
            .slidingWindowSize(10)
            .minimumNumberOfCalls(5)
            .waitDurationInOpenState(settings.openFor());
    if (ignored != null) {
      config.ignoreException(ignored);
    }
    return breakers.circuitBreaker(dependency, config.build());
  }

  /** A retry with exponential backoff and jitter, for the failures that {@code retryOn} accepts. */
  public Retry retry(String dependency, Predicate<Throwable> retryOn) {
    var settings = settings(dependency);
    return retries.retry(
        dependency,
        RetryConfig.custom()
            .maxAttempts(settings.maxAttempts())
            .intervalFunction(
                IntervalFunction.ofExponentialRandomBackoff(
                    settings.initialBackoff(), settings.multiplier(), settings.jitter()))
            .retryOnException(retryOn)
            .build());
  }

  /** The Kafka retry: 5 attempts by default, for any failure except being interrupted. */
  public Retry kafkaRetry() {
    return retry(KAFKA, failure -> !(failure instanceof InterruptedException));
  }

  /** A pool of threads of its own, so that a slow dependency cannot take all of the service's. */
  public ThreadPoolBulkhead bulkhead(String dependency) {
    var threads = settings(dependency).threads();
    return bulkheads.bulkhead(
        dependency,
        ThreadPoolBulkheadConfig.custom()
            .coreThreadPoolSize(threads)
            .maxThreadPoolSize(threads)
            .queueCapacity(threads * 2)
            .build());
  }

  /**
   * The call, set to run with the logging context and the current trace of the thread that asks, so
   * that a call moved to another thread stays in the same trace and keeps its correlation id.
   */
  private static <T> Supplier<T> carryingContext(Supplier<T> call) {
    var logging = MDC.getCopyOfContextMap();
    var snapshot = ContextSnapshotFactory.builder().build().captureAll();
    return () -> {
      var before = MDC.getCopyOfContextMap();
      if (logging == null) {
        MDC.clear();
      } else {
        MDC.setContextMap(logging);
      }
      try (var scope = snapshot.setThreadLocals()) {
        return call.get();
      } finally {
        if (before == null) {
          MDC.clear();
        } else {
          MDC.setContextMap(before);
        }
      }
    };
  }

  /**
   * Runs one call on the bulkhead's threads and waits for it for at most {@code timeout}.
   *
   * @param failure makes the exception for a call that timed out or could not run
   */
  public static <T> T onBulkhead(
      ThreadPoolBulkhead bulkhead,
      Supplier<T> call,
      Duration timeout,
      BiFunction<String, Throwable, ? extends RuntimeException> failure) {
    var future = bulkhead.executeSupplier(carryingContext(call)).toCompletableFuture();
    try {
      return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw failure.apply("The call did not finish in time.", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      throw failure.apply("Interrupted while waiting for the call.", e);
    } catch (ExecutionException e) {
      var cause = e.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw failure.apply("The call failed.", cause);
    }
  }
}
