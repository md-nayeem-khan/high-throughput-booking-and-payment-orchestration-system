package com.booking.orchestration.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BookingOrchestrationExceptionTest {

  @Test
  void carriesMessage() {
    assertThat(new BookingOrchestrationException("failed")).hasMessage("failed").hasNoCause();
  }

  @Test
  void carriesCause() {
    var cause = new IllegalStateException("root");

    assertThat(new BookingOrchestrationException("failed", cause))
        .hasMessage("failed")
        .hasCause(cause);
  }
}
