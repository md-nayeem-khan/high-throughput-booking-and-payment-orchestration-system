package com.booking.orchestration.common.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class RecentWritesTest {

  private static final Instant AT = Instant.parse("2026-02-10T12:00:00Z");

  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  RecentWritesTest() {
    when(redis.opsForValue()).thenReturn(values);
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void inMemoryKeepsTheLatestWrite() {
    var writes = RecentWrites.inMemory(Duration.ofMinutes(1));
    writes.wrote("alice", AT.plusSeconds(5));
    writes.wrote("alice", AT);

    assertThat(writes.lastWrite("alice")).contains(AT.plusSeconds(5));
    assertThat(writes.lastWrite("bob")).isEmpty();
  }

  @Test
  void inRedisPerServiceForAWhile() {
    var writes = RecentWrites.redis(redis, "booking-service", Duration.ofMinutes(1), meters);
    writes.wrote("alice", AT);
    verify(values)
        .set(
            "platform:db:wrote:booking-service:alice",
            Long.toString(AT.toEpochMilli()),
            Duration.ofMinutes(1));

    when(values.get("platform:db:wrote:booking-service:alice"))
        .thenReturn(Long.toString(AT.toEpochMilli()));
    assertThat(writes.lastWrite("alice")).contains(AT);
    assertThat(writes.lastWrite("bob")).isEmpty();
  }

  @Test
  void withRedisDownTheCallerReadsFromThePrimary() {
    var writes = RecentWrites.redis(redis, "booking-service", Duration.ofMinutes(1), meters);
    when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
    doThrow(new RedisConnectionFailureException("down"))
        .when(values)
        .set(anyString(), anyString(), eq(Duration.ofMinutes(1)));

    writes.wrote("alice", AT);

    assertThat(writes.lastWrite("alice")).contains(Instant.MAX);
    assertThat(meters.get("platform.db.recent.writes.errors").counters()).hasSize(2);
  }

  @Test
  void theCallerIsWhoeverIsSignedIn() {
    var identity = CallerIdentity.fromSecurityContext();
    assertThat(identity.current()).isEmpty();

    var anonymous =
        new AnonymousAuthenticationToken(
            "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
    SecurityContextHolder.getContext().setAuthentication(anonymous);
    assertThat(identity.current()).isEmpty();

    var notYet = new TestingAuthenticationToken("alice", "secret");
    notYet.setAuthenticated(false);
    SecurityContextHolder.getContext().setAuthentication(notYet);
    assertThat(identity.current()).isEmpty();

    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("alice", "secret", List.of()));
    assertThat(identity.current()).contains("alice");
  }

  @Test
  void aReplicaUrlIsThePrimarysOnAnotherHost() {
    assertThat(
            PlatformDataSourceAutoConfiguration.replicaUrl(
                "jdbc:postgresql://postgres:5432/booking_db?sslmode=verify-full", "replica-1"))
        .isEqualTo("jdbc:postgresql://replica-1:5432/booking_db?sslmode=verify-full");
    assertThat(
            PlatformDataSourceAutoConfiguration.replicaUrl(
                "jdbc:postgresql://localhost:15432/booking_db", "localhost:15433"))
        .isEqualTo("jdbc:postgresql://localhost:15433/booking_db");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> PlatformDataSourceAutoConfiguration.replicaUrl("jdbc:h2:mem:x", "r"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
