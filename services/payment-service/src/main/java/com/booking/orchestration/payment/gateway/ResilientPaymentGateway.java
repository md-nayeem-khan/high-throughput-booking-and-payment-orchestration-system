package com.booking.orchestration.payment.gateway;

import java.util.function.Supplier;

import com.booking.orchestration.common.resilience.PlatformResilience;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadConfig;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;

/**
 * Puts the provider behind a bulkhead (a pool of {@code maxConcurrentCalls} threads), a timeout on
 * every attempt, a circuit breaker that counts every attempt, and a retry with exponential backoff
 * around those. Only a call that threw is retried: an answer, even UNKNOWN, is returned to the
 * caller, whose idempotency key makes repeating it later safe. Every call carries one key, so a
 * retry after a timeout cannot charge twice.
 */
public class ResilientPaymentGateway implements PaymentGateway {

  static final String NAME = "paymentGateway";

  private final PaymentGateway provider;
  private final GatewayProperties properties;
  private final ThreadPoolBulkhead bulkhead;
  private final CircuitBreaker breaker;
  private final Retry retry;

  /** With registries of its own, so that nothing but the caller sees its metrics. */
  public ResilientPaymentGateway(PaymentGateway provider, GatewayProperties properties) {
    this(
        provider,
        properties,
        CircuitBreakerRegistry.ofDefaults(),
        RetryRegistry.ofDefaults(),
        ThreadPoolBulkheadRegistry.ofDefaults());
  }

  /**
   * In the given registries, which publish their circuit breakers, retries and pools as metrics.
   */
  public ResilientPaymentGateway(
      PaymentGateway provider,
      GatewayProperties properties,
      CircuitBreakerRegistry breakers,
      RetryRegistry retries,
      ThreadPoolBulkheadRegistry bulkheads) {
    this.provider = provider;
    this.properties = properties;
    this.bulkhead =
        bulkheads.bulkhead(
            NAME,
            ThreadPoolBulkheadConfig.custom()
                .coreThreadPoolSize(properties.maxConcurrentCalls())
                .maxThreadPoolSize(properties.maxConcurrentCalls())
                .queueCapacity(properties.maxConcurrentCalls() * 2)
                .build());
    this.breaker =
        breakers.circuitBreaker(
            NAME,
            CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .waitDurationInOpenState(java.time.Duration.ofSeconds(30))
                .build());
    this.retry =
        retries.retry(
            NAME,
            RetryConfig.custom()
                .maxAttempts(properties.maxAttempts())
                .intervalFunction(
                    IntervalFunction.ofExponentialRandomBackoff(
                        properties.initialBackoff(),
                        properties.backoffMultiplier(),
                        properties.jitter()))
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
    return PlatformResilience.onBulkhead(
        bulkhead, call, properties.timeout(), GatewayUnavailableException::new);
  }

  private static boolean retryable(Throwable failure) {
    return !(failure instanceof CallNotPermittedException)
        && !(failure instanceof BulkheadFullException);
  }
}
