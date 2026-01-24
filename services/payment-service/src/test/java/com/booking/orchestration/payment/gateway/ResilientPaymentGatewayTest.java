package com.booking.orchestration.payment.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

class ResilientPaymentGatewayTest {

  private static final PaymentGateway.Result OK =
      new PaymentGateway.Result(PaymentGateway.Outcome.APPROVED, "auth_1", Map.of());

  private ResilientPaymentGateway gateway;

  private ResilientPaymentGateway over(
      PaymentGateway provider, Duration timeout, int attempts, int concurrent) {
    gateway =
        new ResilientPaymentGateway(
            provider,
            new GatewayProperties(
                "simulated",
                null,
                null,
                null,
                timeout,
                attempts,
                Duration.ofMillis(10),
                2,
                0.5,
                concurrent));
    return gateway;
  }

  @AfterEach
  void stop() throws Exception {
    if (gateway != null) {
      gateway.close();
    }
  }

  /** A provider whose authorize does what the test says; the rest is unused. */
  private interface Authorize {
    PaymentGateway.Result run();
  }

  private static PaymentGateway provider(Authorize authorize) {
    return new SimulatedPaymentGateway() {
      @Override
      public Result authorize(String key, String token, long amountMinor, String currency) {
        return authorize.run();
      }
    };
  }

  @Test
  void passesAnAnswerThrough() {
    assertThat(over(provider(() -> OK), Duration.ofSeconds(1), 3, 10).authorize("k", "t", 1, "USD"))
        .isEqualTo(OK);
  }

  @Test
  void retriesAThrowingCallAndSucceeds() {
    var calls = new AtomicInteger();
    var g =
        over(
            provider(
                () -> {
                  if (calls.incrementAndGet() < 3) {
                    throw new IllegalStateException("503");
                  }
                  return OK;
                }),
            Duration.ofSeconds(1),
            3,
            10);

    assertThat(g.authorize("k", "t", 1, "USD")).isEqualTo(OK);
    assertThat(calls).hasValue(3);
  }

  @Test
  void givesUpAfterTheConfiguredAttempts() {
    var calls = new AtomicInteger();
    var g =
        over(
            provider(
                () -> {
                  calls.incrementAndGet();
                  throw new IllegalStateException("503");
                }),
            Duration.ofSeconds(1),
            3,
            10);

    assertThatThrownBy(() -> g.authorize("k", "t", 1, "USD"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(calls).hasValue(3);
  }

  @Test
  void doesNotRetryAnUnknownAnswer() {
    var calls = new AtomicInteger();
    var g =
        over(
            provider(
                () -> {
                  calls.incrementAndGet();
                  return PaymentGateway.Result.unknown("unclear");
                }),
            Duration.ofSeconds(1),
            3,
            10);

    assertThat(g.authorize("k", "t", 1, "USD").outcome()).isEqualTo(PaymentGateway.Outcome.UNKNOWN);
    assertThat(calls).hasValue(1);
  }

  @Test
  void aSlowCallTimesOut() {
    var g =
        over(
            provider(
                () -> {
                  try {
                    Thread.sleep(2_000);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  return OK;
                }),
            Duration.ofMillis(100),
            1,
            10);

    assertThatThrownBy(() -> g.authorize("k", "t", 1, "USD"))
        .isInstanceOf(GatewayUnavailableException.class);
  }

  @Test
  void theCircuitOpensAfterRepeatedFailures() {
    var g =
        over(
            provider(
                () -> {
                  throw new IllegalStateException("503");
                }),
            Duration.ofSeconds(1),
            1,
            10);

    for (var i = 0; i < 5; i++) {
      assertThatThrownBy(() -> g.authorize("k", "t", 1, "USD"))
          .isInstanceOf(IllegalStateException.class);
    }
    assertThat(g.circuitBreaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThatThrownBy(() -> g.authorize("k", "t", 1, "USD"))
        .isInstanceOf(CallNotPermittedException.class);
  }

  @Test
  void refusesCallsBeyondTheBulkhead() throws Exception {
    var release = new CountDownLatch(1);
    var g =
        over(
            provider(
                () -> {
                  try {
                    release.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  return OK;
                }),
            Duration.ofSeconds(10),
            1,
            1);

    // One thread, a queue of two: the first three calls are taken, the fourth is turned away
    var threads = new Thread[3];
    for (var i = 0; i < threads.length; i++) {
      threads[i] = new Thread(() -> g.authorize("k", "t", 1, "USD"));
      threads[i].start();
    }
    Thread.sleep(300);

    assertThatThrownBy(() -> g.authorize("k", "t", 1, "USD"))
        .isInstanceOf(BulkheadFullException.class);
    release.countDown();
    for (var t : threads) {
      t.join();
    }
  }

  @Test
  void guardsEveryOperationAndLeavesWebhooksUnguarded() {
    var g = over(new SimulatedPaymentGateway(), Duration.ofSeconds(1), 1, 2);

    assertThat(g.capture("c", "auth_1", 1, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(g.voidAuthorization("v", "auth_1").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(g.refund("r", "cap_1", 1, "USD").outcome())
        .isEqualTo(PaymentGateway.Outcome.APPROVED);
    assertThat(g.status("auth_x").outcome()).isEqualTo(PaymentGateway.Outcome.DECLINED);
    assertThat(g.verifyWebhook("{}", "simulated")).isTrue();
  }

  @Test
  void usesTheDocumentedDefaults() {
    var defaults = new GatewayProperties(null, null, null, null, null, 0, null, 0, 0, 0);

    assertThat(defaults.mode()).isEqualTo("simulated");
    assertThat(defaults.timeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(defaults.maxAttempts()).isEqualTo(3);
    assertThat(defaults.maxConcurrentCalls()).isEqualTo(10);
    assertThat(defaults.backoffMultiplier()).isEqualTo(2.0);
    assertThat(defaults.jitter()).isEqualTo(0.5);
  }
}
