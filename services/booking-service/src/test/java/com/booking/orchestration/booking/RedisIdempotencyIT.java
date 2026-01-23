package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;

/** The Redis layer in front of the Postgres record: a repeat is answered without either. */
@TestPropertySource(properties = "platform.redis.enabled=true")
class RedisIdempotencyIT extends IntegrationTestBase {

  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);

  static {
    REDIS.start();
  }

  @DynamicPropertySource
  static void redis(DynamicPropertyRegistry registry) {
    registry.add("spring.data.redis.host", REDIS::getHost);
    registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    registry.add("spring.data.redis.timeout", () -> "5s");
    registry.add("spring.data.redis.connect-timeout", () -> "5s");
  }

  @Test
  void aRepeatIsReplayedFromRedisWhenPostgresHasForgottenIt() throws Exception {
    var key = UUID.randomUUID().toString();
    var first = create(key, "item-1", 2).andExpect(status().isCreated());
    var id = body(first).path("bookingId").asText();
    jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ?", user);

    var repeat =
        create(key, "item-1", 2)
            .andExpect(status().isCreated())
            .andExpect(header().string("Idempotent-Replay", "true"))
            .andExpect(header().string("Location", "/api/v1/bookings/" + id));

    assertThat(body(repeat).path("bookingId").asText()).isEqualTo(id);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM bookings WHERE user_id = ?", Integer.class, user))
        .isEqualTo(1);
    INVENTORY.verify(1, postRequestedFor(urlPathMatching(".*/reserve")));
  }

  @Test
  void theSameKeyForAnotherRequestStillGetsTheServicesOwnAnswer() throws Exception {
    var key = UUID.randomUUID().toString();
    create(key, "item-1", 2).andExpect(status().isCreated());

    create(key, "item-1", 3).andExpect(status().isUnprocessableEntity());
  }

  @Test
  void aCancelIsReplayedToo() throws Exception {
    var id = book("item-1");
    var key = UUID.randomUUID().toString();
    cancel(key, id).andExpect(status().isOk());
    jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ?", user);

    cancel(key, id)
        .andExpect(status().isOk())
        .andExpect(header().string("Idempotent-Replay", "true"));
  }

  @Test
  void aRequestWithoutAKeyIsStillRefused() throws Exception {
    perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/api/v1/bookings")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"itemId\":\"item-1\",\"quantity\":1}"))
        .andExpect(status().isBadRequest());
  }
}
