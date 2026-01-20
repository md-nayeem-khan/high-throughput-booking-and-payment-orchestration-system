package com.booking.orchestration.payment.gateway;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadConfig;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;

/**
 * Puts the provider behind a bulkhead (a pool of {@code maxConcurrentCalls} threads), a timeout on
 * every attempt, a circuit breaker that counts every attempt, and a retry with exponential backoff
 * around those. Only a call that threw is retried: an answer, even UNKNOWN, is returned to the
 * caller, whose idempotency key makes repeating it later safe. Every call carries one key, so a
 * retry after a timeout cannot charge twice.
 */
public class ResilientPaymentGateway implements PaymentGateway {

  private final PaymentGateway provider;
  private final GatewayProperties properties;
  private final ThreadPoolBulkhead bulkhead;
  private final CircuitBreaker breaker;
  private final Retry retry;

  public ResilientPaymentGateway(PaymentGateway provider, GatewayProperties properties) {
    this.provider = provider;
    this.properties = properties;
    this.bulkhead =
        ThreadPoolBulkhead.of(
            "paymentGateway",
            ThreadPoolBulkheadConfig.custom()
                .coreThreadPoolSize(properties.maxConcurrentCalls())
                .maxThreadPoolSize(properties.maxConcurrentCalls())
                .queueCapacity(properties.maxConcurrentCalls() * 2)
                .build());
    this.breaker =
        CircuitBreaker.of(
            "paymentGateway",
            CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .waitDurationInOpenState(java.time.Duration.ofSeconds(30))
                .build());
    this.retry =
        Retry.of(
            "paymentGateway",
            RetryConfig.custom()
                .maxAttempts(properties.maxAttempts())
                .intervalFunction(
                    IntervalFunction.ofExponentialBackoff(
                        properties.initialBackoff(), properties.backoffMultiplier()))
                .retryOnException(ResilientPaymentGateway::retryable)
                .build());
  }

  CircuitBreaker circuitBreaker() {
    return breaker;
  }

  @Override
  public Result authorize(String idempotencyKey, String token, long amountMinor, String currency) {
    return guarded(() -> provider.authorize(idempotencyKey, token, amountMinor, currency));
  }

  @Override
  public Result capture(
      String idempotencyKey, String reference, long amountMinor, String currency) {
    return guarded(() -> provider.capture(idempotencyKey, reference, amountMinor, currency));
  }

  @Override
  public Result voidAuthorization(String idempotencyKey, String reference) {
    return guarded(() -> provider.voidAuthorization(idempotencyKey, reference));
  }

  @Override
  public Result refund(String idempotencyKey, String reference, long amountMinor, String currency) {
    return guarded(() -> provider.refund(idempotencyKey, reference, amountMinor, currency));
  }

  @Override
  public Result status(String reference) {
    return guarded(() -> provider.status(reference));
  }

  @Override
  public boolean verifyWebhook(String rawBody, String signatureHeader) {
    return provider.verifyWebhook(rawBody, signatureHeader);
  }

  /** Stops the threads of the bulkhead. */
  public void close() throws Exception {
    bulkhead.close();
  }

  private Result guarded(Supplier<Result> call) {
    return Retry.decorateSupplier(
            retry, CircuitBreaker.decorateSupplier(breaker, () -> onBulkhead(call)))
        .get();
  }

  /** One attempt: runs on the bulkhead's threads and gives up after the timeout. */
  private Result onBulkhead(Supplier<Result> call) {
    var future = bulkhead.executeSupplier(call).toCompletableFuture();
    try {
      return future.get(properties.timeout().toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new GatewayUnavailableException("The gateway did not answer in time.", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      future.cancel(true);
      throw new GatewayUnavailableException("Interrupted while waiting for the gateway.", e);
    } catch (ExecutionException e) {
      var cause = e.getCause();
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new GatewayUnavailableException("The gateway call failed.", cause);
    }
  }

  private static boolean retryable(Throwable failure) {
    return !(failure instanceof CallNotPermittedException)
        && !(failure instanceof BulkheadFullException);
  }
}
