package com.booking.orchestration.apigateway.filter;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** The order of the gateway's filters. Spring Security runs at -100. */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class FilterOrder {

  public static final int REQUEST_ID = -400;
  public static final int CORS = -300;

  /** Before authentication, so a flood of bad tokens is limited as well. */
  public static final int IP_RATE_LIMIT = -200;

  public static final int USER_RATE_LIMIT = 100;
  public static final int IDEMPOTENCY_KEY = 200;
}
