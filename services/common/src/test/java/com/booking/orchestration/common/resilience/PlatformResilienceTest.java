package com.booking.orchestration.common.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.retry.MaxRetriesExceededException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;

class PlatformResilienceTest {

  private final PlatformResilience resilience = PlatformResilience.withDefaults();

  @Test
  void defaultsAreTheDesigns() {
    assertThat(resilience.settings("inventory").maxAttempts()).isEqualTo(3);
    assertThat(resilience.settings("inventory").threads()).isEqualTo(20);
    assertThat(resilience.settings("database").maxAttempts()).isEqualTo(3);
    assertThat(resilience.settings("kafka").maxAttempts()).isEqualTo(5);
    assertThat(resilience.settings("kafka").failureRateThreshold()).isEqualTo(50);
    assertThatThrownBy(() -> resilience.settings("payment"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void propertiesCanBeOverriddenAndOutOfRangeValuesFallBack() {
    var given =
        new ResilienceProperties.Dependency(
            7, Duration.ofSeconds(1), 3, 0.2, 4, 60, Duration.ofSeconds(5));
    var properties =
        new ResilienceProperties(
            given, null, new ResilienceProperties.Dependency(0, null, 0, 5, 0, 500, null));

    assertThat(properties.inventory()).isEqualTo(given);
    assertThat(properties.kafka().jitter()).isEqualTo(0.5);
    assertThat(properties.kafka().failureRateThreshold()).isEqualTo(50);
    assertThat(properties.kafka().maxAttempts()).isEqualTo(5);
  }

  @Test
  void theCircuitOpensAtHalfOfTheCallsFailing() {
    var breaker = resilience.circuitBreaker("inventory", null);

    assertThat(breaker.getCircuitBreakerConfig().getFailureRateThreshold()).isEqualTo(50);
    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(
              () ->
                  breaker.executeSupplier(
                      () -> {
                        throw new IllegalStateException("down");
                      }))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(breaker.getState().name()).isEqualTo("OPEN");
  }

  @Test
  void failuresThatAreAnswersDoNotCountAgainstTheCircuit() {
    var breaker =
        resilience.circuitBreaker(
            "inventory", failure -> failure instanceof IllegalArgumentException);

    for (var i = 0; i < 20; i++) {
      assertThatThrownBy(
              () ->
                  breaker.executeSupplier(
                      () -> {
                        throw new IllegalArgumentException("sold out");
                      }))
          .isInstanceOf(IllegalArgumentException.class);
    }

    assertThat(breaker.getState().name()).isEqualTo("CLOSED");
  }

  @Test
  void asksForTheSameCircuitTwice() {
    assertThat(resilience.circuitBreaker("inventory", null))
        .isSameAs(resilience.circuitBreaker("inventory", null));
  }

  @Test
  void theKafkaRetryTriesFiveTimesAndThenGivesUp() {
    var retry = resilience.kafkaRetry();
    var calls = new AtomicInteger();

    assertThatThrownBy(
            () ->
                io.github.resilience4j.retry.Retry.decorateRunnable(
                        retry,
                        () -> {
                          calls.incrementAndGet();
                          throw new IllegalStateException("broker down");
                        })
                    .run())
        .isInstanceOf(IllegalStateException.class);

    assertThat(calls).hasValue(5);
  }

  @Test
  void theKafkaRetryDoesNotRetryAnInterruption() {
    var retry = resilience.kafkaRetry();

    assertThat(retry.getRetryConfig().getExceptionPredicate().test(new InterruptedException()))
        .isFalse();
    assertThat(retry.getRetryConfig().getExceptionPredicate().test(new RuntimeException()))
        .isTrue();
  }

  @Test
  void waitsGrowAndAreRandomized() {
    var retry = resilience.retry("database", failure -> true);
    var function = retry.getRetryConfig().getIntervalFunction();

    var first = new HashSet<Long>();
    for (var i = 0; i < 50; i++) {
      first.add(function.apply(1));
    }

    // 100 ms, give or take half: never the same twice in a row for long, and within bounds
    assertThat(first).hasSizeGreaterThan(10).allMatch(ms -> ms >= 50 && ms <= 150);
    // Two doublings on: 400 ms, give or take half
    assertThat(function.apply(3)).isBetween(200L, 600L);
  }

  @Test
  void theDatabaseRetryOnlyRetriesWhatItIsGiven() {
    var retry = resilience.retry("database", failure -> failure instanceof IllegalStateException);

    assertThat(retry.getRetryConfig().getMaxAttempts()).isEqualTo(3);
    assertThat(retry.getRetryConfig().getExceptionPredicate().test(new IllegalArgumentException()))
        .isFalse();
    assertThat(MaxRetriesExceededException.class).isNotNull();
  }

  @Test
  void theInventoryPoolHasTwentyThreads() {
    var pool = resilience.bulkhead("inventory");

    assertThat(pool.getBulkheadConfig().getCoreThreadPoolSize()).isEqualTo(20);
    assertThat(pool.getBulkheadConfig().getMaxThreadPoolSize()).isEqualTo(20);
  }

  @Test
  void runsACallOnThePoolAndReturnsItsResult() {
    var pool = resilience.bulkhead("database");

    var result =
        PlatformResilience.onBulkhead(
            pool, () -> Thread.currentThread().getName(), Duration.ofSeconds(5), TestFailure::new);

    assertThat(result).contains("bulkhead");
  }

  @Test
  void theCallKeepsTheLoggingContextOfItsCaller() {
    var pool = resilience.bulkhead("database");
    MDC.put("correlationId", "order-7");
    try {
      var seen =
          PlatformResilience.onBulkhead(
              pool, () -> MDC.get("correlationId"), Duration.ofSeconds(5), TestFailure::new);

      assertThat(seen).isEqualTo("order-7");
    } finally {
      MDC.clear();
    }
  }

  @Test
  void theCallStaysInTheTraceOfItsCaller() {
    var pool = resilience.bulkhead("database");
    var registry = ObservationRegistry.create();
    registry.observationConfig().observationHandler(context -> true);
    var observation = Observation.start("caller", registry);

    try (var scope = observation.openScope()) {
      var seen =
          PlatformResilience.onBulkhead(
              pool, registry::getCurrentObservation, Duration.ofSeconds(5), TestFailure::new);

      assertThat(seen).isSameAs(observation);
    } finally {
      observation.stop();
    }
  }

  @Test
  void givesUpWhenTheCallIsTooSlow() {
    var pool = resilience.bulkhead("database");
    var release = new CountDownLatch(1);

    assertThatThrownBy(
            () ->
                PlatformResilience.onBulkhead(
                    pool,
                    () -> {
                      await(release);
                      return "late";
                    },
                    Duration.ofMillis(100),
                    TestFailure::new))
        .isInstanceOf(TestFailure.class)
        .hasMessageContaining("in time");
    release.countDown();
  }

  @Test
  void passesOnARuntimeFailureOfTheCall() {
    var pool = resilience.bulkhead("database");

    assertThatThrownBy(
            () ->
                PlatformResilience.onBulkhead(
                    pool,
                    () -> {
                      throw new IllegalStateException("boom");
                    },
                    Duration.ofSeconds(5),
                    TestFailure::new))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("boom");
  }

  @Test
  void wrapsACheckedFailureOfTheCall() {
    var pool = resilience.bulkhead("database");
    Supplier<String> sneaky =
        () -> {
          PlatformResilienceTest.<RuntimeException>sneak(new java.io.IOException("disk"));
          return null;
        };

    assertThatThrownBy(
            () ->
                PlatformResilience.onBulkhead(
                    pool, sneaky, Duration.ofSeconds(5), TestFailure::new))
        .isInstanceOf(TestFailure.class)
        .hasMessageContaining("failed")
        .hasCauseInstanceOf(java.io.IOException.class);
  }

  @Test
  void refusesWhenThePoolAndItsQueueAreFull() {
    var pool = resilience.bulkhead("database");
    var release = new CountDownLatch(1);
    // 10 threads and a queue of 20 fill up; the next call is refused at once
    for (var i = 0; i < 30; i++) {
      pool.executeSupplier(
          () -> {
            await(release);
            return null;
          });
    }

    assertThatThrownBy(
            () ->
                PlatformResilience.onBulkhead(
                    pool, () -> "x", Duration.ofSeconds(1), TestFailure::new))
        .isInstanceOf(BulkheadFullException.class);
    release.countDown();
  }

  @Test
  void anInterruptedWaitIsReportedAndKeepsTheFlag() throws Exception {
    var pool = resilience.bulkhead("database");
    var release = new CountDownLatch(1);
    var outcome = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
    var thread =
        new Thread(
            () -> {
              try {
                PlatformResilience.onBulkhead(
                    pool,
                    () -> {
                      await(release);
                      return null;
                    },
                    Duration.ofSeconds(30),
                    TestFailure::new);
              } catch (RuntimeException e) {
                outcome.set(e);
                interrupted.set(Thread.currentThread().isInterrupted());
              }
            });
    thread.start();
    Thread.sleep(300);
    thread.interrupt();
    thread.join(5000);
    release.countDown();

    assertThat(outcome.get()).isInstanceOf(TestFailure.class).hasMessageContaining("Interrupted");
    assertThat(interrupted).isTrue();
  }

  static class TestFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    TestFailure(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneak(Throwable failure) throws E {
    throw (E) failure;
  }

  @Test
  void aDependencyUnavailableExceptionCarriesItsCause() {
    var cause = new IllegalStateException("root");

    assertThat(new DependencyUnavailableException("down", cause))
        .hasMessage("down")
        .hasCause(cause);
  }
}
