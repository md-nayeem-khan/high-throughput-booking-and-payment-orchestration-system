package com.booking.orchestration.common.health;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.apache.kafka.clients.admin.Admin;
import org.springframework.boot.actuate.health.AbstractHealthIndicator;
import org.springframework.boot.actuate.health.Health;

/**
 * Reports whether the Kafka cluster answers: asks it for its brokers, and is UP if there is at
 * least one. The client is kept between checks, and replaced after a failed one.
 */
public class KafkaHealthIndicator extends AbstractHealthIndicator {

  private final Supplier<Admin> clients;
  private final Duration timeout;
  private Admin client;

  public KafkaHealthIndicator(Supplier<Admin> clients, Duration timeout) {
    super("Kafka health check failed");
    this.clients = clients;
    this.timeout = timeout;
  }

  @Override
  protected synchronized void doHealthCheck(Health.Builder health) throws Exception {
    try {
      if (client == null) {
        client = clients.get();
      }
      var cluster = client.describeCluster();
      var brokers = cluster.nodes().get(timeout.toMillis(), TimeUnit.MILLISECONDS).size();
      if (brokers == 0) {
        health.down().withDetail("brokers", 0);
        return;
      }
      health.up().withDetail("brokers", brokers);
    } catch (TimeoutException | ExecutionException e) {
      discardClient();
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      discardClient();
      throw e;
    }
  }

  private void discardClient() {
    if (client != null) {
      client.close(Duration.ofSeconds(1));
      client = null;
    }
  }

  /** Closes the client. */
  public synchronized void close() {
    discardClient();
  }
}
