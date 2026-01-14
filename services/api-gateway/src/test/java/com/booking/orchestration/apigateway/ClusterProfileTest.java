package com.booking.orchestration.apigateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.context.ActiveProfiles;

import io.lettuce.core.cluster.ClusterClientOptions;

@SpringBootTest(
    properties = {"JWT_JWK_SET_URI=http://localhost/jwks", "JWT_ISSUER=http://localhost"})
@ActiveProfiles("cluster")
class ClusterProfileTest {

  @Autowired private LettuceConnectionFactory redis;

  @Test
  void connectsToTheRedisClusterAndFollowsFailover() {
    assertThat(redis.getClusterConfiguration().getClusterNodes()).hasSize(6);
    var client = redis.getClientConfiguration().getClientOptions().orElseThrow();
    assertThat(client)
        .isInstanceOfSatisfying(
            ClusterClientOptions.class,
            options -> {
              var refresh = options.getTopologyRefreshOptions();
              assertThat(refresh.isPeriodicRefreshEnabled()).isTrue();
              assertThat(refresh.getAdaptiveRefreshTriggers()).isNotEmpty();
            });
  }
}
