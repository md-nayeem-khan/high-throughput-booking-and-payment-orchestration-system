package com.booking.orchestration.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.booking.orchestration.common.CommonTestApplication;
import com.booking.orchestration.common.cache.RedisContainer;
import com.booking.orchestration.common.testapp.DemoController;

@SpringBootTest(classes = CommonTestApplication.class, properties = "platform.redis.enabled=true")
@AutoConfigureMockMvc
class IdempotencyIT {

  @DynamicPropertySource
  static void redis(DynamicPropertyRegistry registry) {
    registry.add("spring.data.redis.host", RedisContainer::host);
    registry.add("spring.data.redis.port", RedisContainer::port);
  }

  @Autowired MockMvc http;
  @Autowired IdempotencyService service;
  @Autowired StringRedisTemplate redis;

  @BeforeEach
  void reset() {
    DemoController.RUNS.set(0);
  }

  private static MockHttpServletRequestBuilder send(String path, String key, String body) {
    var request = post(path).contentType(MediaType.APPLICATION_JSON).content(body);
    return key == null ? request : request.header("Idempotency-Key", key);
  }

  private static String key() {
    return UUID.randomUUID().toString();
  }

  @Test
  void aRepeatGetsTheFirstResponseWithoutRunningAgain() throws Exception {
    var key = key();
    var body = "{\"item\":\"a\",\"quantity\":2}";

    http.perform(send("/demo/entity", key, body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.number").value(1))
        .andExpect(header().doesNotExist("Idempotent-Replay"));
    http.perform(send("/demo/entity", key, body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.number").value(1))
        .andExpect(jsonPath("$.item").value("a"))
        .andExpect(header().string("Location", "/demo/a"))
        .andExpect(header().string("Idempotent-Replay", "true"));

    assertThat(DemoController.RUNS).hasValue(1);
  }

  @Test
  void replaysATextBodyAsItWas() throws Exception {
    var key = key();
    var body = "{\"item\":\"a\",\"quantity\":2}";

    http.perform(send("/demo/text", key, body)).andExpect(status().isOk());
    http.perform(send("/demo/text", key, body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.n").value(1))
        .andExpect(header().string("Idempotent-Replay", "true"));

    assertThat(DemoController.RUNS).hasValue(1);
  }

  @Test
  void replaysAnEmptyResponse() throws Exception {
    var key = key();

    http.perform(send("/demo/empty", key, "{}")).andExpect(status().isNoContent());
    http.perform(send("/demo/empty", key, "{}"))
        .andExpect(status().isNoContent())
        .andExpect(header().string("Idempotent-Replay", "true"));

    assertThat(DemoController.RUNS).hasValue(1);
  }

  @Test
  void replaysAMethodThatReturnsTheBodyItself() throws Exception {
    var key = key();
    var body = "{\"item\":\"b\",\"quantity\":1}";

    http.perform(send("/demo/plain", key, body)).andExpect(jsonPath("$.number").value(1));
    http.perform(send("/demo/plain", key, body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.number").value(1))
        .andExpect(jsonPath("$.item").value("b"));

    assertThat(DemoController.RUNS).hasValue(1);
  }

  @Test
  void aDifferentKeyRunsAgain() throws Exception {
    var body = "{\"item\":\"a\",\"quantity\":2}";

    http.perform(send("/demo/entity", key(), body)).andExpect(jsonPath("$.number").value(1));
    http.perform(send("/demo/entity", key(), body)).andExpect(jsonPath("$.number").value(2));
  }

  @Test
  void theSameKeyForADifferentRequestIsLeftToTheMethod() throws Exception {
    var key = key();

    http.perform(send("/demo/entity", key, "{\"item\":\"a\",\"quantity\":1}"))
        .andExpect(jsonPath("$.number").value(1));
    http.perform(send("/demo/entity", key, "{\"item\":\"a\",\"quantity\":2}"))
        .andExpect(jsonPath("$.number").value(2))
        .andExpect(header().doesNotExist("Idempotent-Replay"));
  }

  @Test
  void aFailureIsNotRememberedSoTheRepeatRuns() throws Exception {
    var key = key();

    try {
      http.perform(send("/demo/fails", key, "{}"));
    } catch (Exception expected) {
      // The first attempt throws
    }
    http.perform(send("/demo/fails", key, "{}"))
        .andExpect(status().isOk())
        .andExpect(header().doesNotExist("Idempotent-Replay"));

    assertThat(DemoController.RUNS).hasValue(2);
  }

  @Test
  void anErrorResponseIsNotRemembered() throws Exception {
    var key = key();

    http.perform(send("/demo/rejected", key, "{}")).andExpect(status().isConflict());
    http.perform(send("/demo/rejected", key, "{}")).andExpect(status().isConflict());

    assertThat(DemoController.RUNS).hasValue(2);
  }

  @Test
  void anAcceptedResponseIsNotFinalSoARepeatRunsAgain() throws Exception {
    var key = key();

    http.perform(send("/demo/accepted", key, "{}")).andExpect(status().isAccepted());
    http.perform(send("/demo/accepted", key, "{}")).andExpect(status().isAccepted());

    assertThat(DemoController.RUNS).hasValue(2);
  }

  @Test
  void aMissingKeyJustRunsTheMethod() throws Exception {
    http.perform(send("/demo/entity", null, "{\"item\":\"a\",\"quantity\":1}"))
        .andExpect(status().isCreated());
    http.perform(send("/demo/entity", null, "{\"item\":\"a\",\"quantity\":1}"))
        .andExpect(jsonPath("$.number").value(2));
  }

  @Test
  void aTooLongKeyJustRunsTheMethod() throws Exception {
    var key = "k".repeat(101);

    http.perform(send("/demo/entity", key, "{\"item\":\"a\",\"quantity\":1}"));
    http.perform(send("/demo/entity", key, "{\"item\":\"a\",\"quantity\":1}"))
        .andExpect(jsonPath("$.number").value(2));
  }

  @Test
  void readsTheKeyFromTheNamedHeader() throws Exception {
    var key = key();

    http.perform(post("/demo/custom").header("X-Request-Id", key)).andExpect(status().isOk());
    http.perform(post("/demo/custom").header("X-Request-Id", key))
        .andExpect(header().string("Idempotent-Replay", "true"));

    assertThat(DemoController.RUNS).hasValue(1);
  }

  @Test
  void aMethodThatReturnsNothingIsNotRemembered() throws Exception {
    var key = key();

    http.perform(send("/demo/null", key, "{}")).andExpect(status().isOk());
    http.perform(send("/demo/null", key, "{}")).andExpect(status().isOk());

    assertThat(DemoController.RUNS).hasValue(2);
  }

  @Test
  void keepsAResponseForTwentyFourHours() throws Exception {
    redis.execute(
        (org.springframework.data.redis.core.RedisCallback<Object>)
            connection -> {
              connection.serverCommands().flushDb();
              return null;
            });
    http.perform(send("/demo/entity", key(), "{\"item\":\"a\",\"quantity\":1}"));

    var keys = redis.keys("idem:*");
    assertThat(keys).isNotEmpty();
    var ttl = redis.getExpire(keys.iterator().next());
    assertThat(ttl).isBetween(23L * 3600, 24L * 3600);
  }

  @Test
  void theServiceSaysWhatItKnows() {
    var scope = "user\nop";
    var key = key();

    assertThat(service.begin(scope, key, "h1").state()).isEqualTo(IdempotencyService.State.NEW);
    assertThat(service.begin(scope, key, "h1").state())
        .isEqualTo(IdempotencyService.State.IN_PROGRESS);
    assertThat(service.begin(scope, key, "h2").state())
        .isEqualTo(IdempotencyService.State.MISMATCH);

    var result = new StoredResult(201, java.util.Map.of("Location", "/x"), "{}", false);
    service.complete(scope, key, "h1", result);

    var again = service.begin(scope, key, "h1");
    assertThat(again.state()).isEqualTo(IdempotencyService.State.COMPLETED);
    assertThat(again.result()).isEqualTo(result);
  }

  @Test
  void releasingAClaimLetsTheNextRequestStart() {
    var key = key();
    service.begin("s", key, "h");

    service.release("s", key);

    assertThat(service.begin("s", key, "h").state()).isEqualTo(IdempotencyService.State.NEW);
  }

  @Test
  void usersDoNotShareKeys() {
    var key = key();

    assertThat(service.begin("alice\nop", key, "h").state())
        .isEqualTo(IdempotencyService.State.NEW);
    assertThat(service.begin("bob\nop", key, "h").state()).isEqualTo(IdempotencyService.State.NEW);
  }
}
