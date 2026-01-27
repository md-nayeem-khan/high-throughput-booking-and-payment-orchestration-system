package com.booking.orchestration.common.tracing;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives each request a correlation id and puts it in the logging context, so that every log line of
 * the request carries it. The id is the caller's {@code X-Correlation-Id}, or else the gateway's
 * {@code X-Request-Id}, or else a new one; it is echoed in the response and passed on by the
 * service's HTTP clients. Where the trace id says which call tree a line belongs to, the
 * correlation id is the one a client can quote.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

  public static final String HEADER = "X-Correlation-Id";
  public static final String REQUEST_ID_HEADER = "X-Request-Id";
  public static final String MDC_KEY = "correlationId";

  /** Ids end up in logs, so anything else a client sends is replaced. */
  private static final Pattern USABLE = Pattern.compile("[A-Za-z0-9._-]{1,64}");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var id = usable(request.getHeader(HEADER));
    if (id == null) {
      id = usable(request.getHeader(REQUEST_ID_HEADER));
    }
    if (id == null) {
      id = UUID.randomUUID().toString();
    }
    var outer = MDC.get(MDC_KEY);
    MDC.put(MDC_KEY, id);
    response.setHeader(HEADER, id);
    try {
      chain.doFilter(request, response);
    } finally {
      if (outer == null) {
        MDC.remove(MDC_KEY);
      } else {
        MDC.put(MDC_KEY, outer);
      }
    }
  }

  private static String usable(String candidate) {
    return candidate != null && USABLE.matcher(candidate).matches() ? candidate : null;
  }
}
