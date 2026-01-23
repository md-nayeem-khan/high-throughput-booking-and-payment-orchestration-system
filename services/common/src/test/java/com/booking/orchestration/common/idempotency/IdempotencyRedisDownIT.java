package com.booking.orchestration.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.common.cache.RedisContainer;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class IdempotencyRedisDownIT {

  @Test
  void neverFailsARequestBecauseRedisIsDown() {
    var down = RedisContainer.connections(false);
    var meters = new SimpleMeterRegistry();
    var service =
        new IdempotencyService(
            RedisContainer.template(down),
            new ObjectMapper(),
            new IdempotencyProperties(null, null, null),
            meters);

    assertThat(service.begin("s", "k", "h").state()).isEqualTo(IdempotencyService.State.BYPASS);
    service.complete("s", "k", "h", new StoredResult(200, java.util.Map.of(), "x", true));
    service.release("s", "k");

    assertThat(meters.counter("platform.idempotency.requests", "state", "BYPASS").count())
        .isEqualTo(1);
    down.destroy();
  }

  @Test
  void propertiesDefaultToTheDesign() {
    var p = new IdempotencyProperties(null, null, null);

    assertThat(p.ttl()).isEqualTo(java.time.Duration.ofHours(24));
    assertThat(p.lockTtl()).isEqualTo(java.time.Duration.ofSeconds(60));
    assertThat(p.keyPrefix()).isEqualTo("idem");
  }
}
