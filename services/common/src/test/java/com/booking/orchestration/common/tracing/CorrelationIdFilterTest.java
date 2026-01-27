package com.booking.orchestration.common.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

  private final CorrelationIdFilter filter = new CorrelationIdFilter();
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @AfterEach
  void clean() {
    MDC.clear();
  }

  /** Runs the filter and returns the id that the request's own code saw in the logging context. */
  private String run() throws Exception {
    var seen = new AtomicReference<String>();
    filter.doFilter(request, response, (req, res) -> seen.set(MDC.get("correlationId")));
    return seen.get();
  }

  @Test
  void usesTheIdTheCallerSent() throws Exception {
    request.addHeader("X-Correlation-Id", "abc-123");

    assertThat(run()).isEqualTo("abc-123");
    assertThat(response.getHeader("X-Correlation-Id")).isEqualTo("abc-123");
  }

  @Test
  void fallsBackToTheGatewaysRequestId() throws Exception {
    request.addHeader("X-Request-Id", "req-9");

    assertThat(run()).isEqualTo("req-9");
    assertThat(response.getHeader("X-Correlation-Id")).isEqualTo("req-9");
  }

  @Test
  void makesOneUpWhenThereIsNone() throws Exception {
    var id = run();

    assertThat(id).hasSize(36);
    assertThat(response.getHeader("X-Correlation-Id")).isEqualTo(id);
  }

  @Test
  void replacesAnIdThatIsNotSafeToLog() throws Exception {
    request.addHeader("X-Correlation-Id", "bad id\r\nforged line");

    var id = run();

    assertThat(id).doesNotContain(" ").hasSize(36);
  }

  @Test
  void leavesNothingInTheContextAfterwards() throws Exception {
    run();

    assertThat(MDC.get("correlationId")).isNull();
  }

  @Test
  void restoresAnIdThatWasThereBefore() throws Exception {
    MDC.put("correlationId", "outer");

    run();

    assertThat(MDC.get("correlationId")).isEqualTo("outer");
  }
}
