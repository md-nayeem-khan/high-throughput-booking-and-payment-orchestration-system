package com.booking.orchestration.common.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.internals.KafkaFutureImpl;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

class KafkaHealthIndicatorTest {

  private static Admin answering(List<Node> brokers) {
    var admin = mock(Admin.class);
    var cluster = mock(DescribeClusterResult.class);
    when(cluster.nodes()).thenReturn(KafkaFuture.completedFuture(brokers));
    when(admin.describeCluster()).thenReturn(cluster);
    return admin;
  }

  private static Admin silent() {
    var admin = mock(Admin.class);
    var cluster = mock(DescribeClusterResult.class);
    when(cluster.nodes()).thenReturn(new KafkaFutureImpl<>());
    when(admin.describeCluster()).thenReturn(cluster);
    return admin;
  }

  @Test
  void isUpWhenABrokerAnswers() {
    var admin = answering(List.of(new Node(1, "kafka", 9092), new Node(2, "kafka", 9093)));
    var indicator = new KafkaHealthIndicator(() -> admin, Duration.ofSeconds(1));

    var health = indicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.UP);
    assertThat(health.getDetails()).containsEntry("brokers", 2);
  }

  @Test
  void isDownWhenThereAreNoBrokers() {
    var indicator = new KafkaHealthIndicator(() -> answering(List.of()), Duration.ofSeconds(1));

    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
  }

  @Test
  void isDownWhenNobodyAnswersAndTriesWithANewClientNextTime() {
    var clients = new AtomicInteger();
    var first = silent();
    var second = answering(List.of(new Node(1, "kafka", 9092)));
    var indicator =
        new KafkaHealthIndicator(
            () -> clients.getAndIncrement() == 0 ? first : second, Duration.ofMillis(100));

    assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    verify(first).close(any(Duration.class));
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    assertThat(clients).hasValue(2);
  }

  @Test
  void isDownWhenTheClusterRefuses() {
    var admin = mock(Admin.class);
    var cluster = mock(DescribeClusterResult.class);
    var failed = new KafkaFutureImpl<java.util.Collection<Node>>();
    failed.completeExceptionally(new org.apache.kafka.common.errors.TimeoutException("no brokers"));
    when(cluster.nodes()).thenReturn(failed);
    when(admin.describeCluster()).thenReturn(cluster);
    var indicator = new KafkaHealthIndicator(() -> admin, Duration.ofSeconds(1));

    var health = indicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails()).containsKey("error");
  }

  @Test
  void keepsTheClientBetweenChecksAndClosesItOnRequest() {
    var clients = new AtomicInteger();
    var admin = answering(List.of(new Node(1, "kafka", 9092)));
    var indicator =
        new KafkaHealthIndicator(
            () -> {
              clients.incrementAndGet();
              return admin;
            },
            Duration.ofSeconds(1));

    indicator.health();
    indicator.health();
    verify(admin, never()).close(any(Duration.class));
    indicator.close();

    assertThat(clients).hasValue(1);
    verify(admin).close(any(Duration.class));
    indicator.close();
  }

  @Test
  void anInterruptedCheckIsDownAndKeepsTheFlag() {
    var indicator =
        new KafkaHealthIndicator(KafkaHealthIndicatorTest::silent, Duration.ofSeconds(30));
    Thread.currentThread().interrupt();

    var status = indicator.health().getStatus();

    assertThat(Thread.interrupted()).isTrue();
    assertThat(status).isEqualTo(Status.DOWN);
  }
}
