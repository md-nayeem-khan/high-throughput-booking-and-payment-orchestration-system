package com.booking.orchestration.apigateway.ratelimit;

import java.time.Duration;

/**
 * The outcome of taking one token.
 *
 * @param remaining whole tokens left
 * @param retryAfter time until the next token; zero if one is left
 * @param reset time until the bucket is full again
 */
record RateLimitDecision(boolean allowed, long remaining, Duration retryAfter, Duration reset) {}
