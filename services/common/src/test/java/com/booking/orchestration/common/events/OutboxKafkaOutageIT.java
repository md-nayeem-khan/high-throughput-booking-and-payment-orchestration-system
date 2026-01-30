package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.booking.orchestration.common.resilience.PlatformResilience;
import com.booking.orchestration.events.InventoryReserved;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Kafka goes away while events are being written. The writes are not affected (they only touch the
 * database), the relay keeps the events and, once the broker is back, publishes every one of them
 * at least once and in order.
 */
class OutboxKafkaOutageIT {

  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"))
          .withStartupTimeout(Duration.ofMinutes(5));

  static {
    POSTGRES.start();
    KAFKA.start();
  }

  private static final Instant NOW = Instant.parse("2026-01-30T12:00:00Z");
  private static final String TOPIC = "inventory-events";

  @Test
  void eventsWaitInTheOutboxWhileKafkaIsDownAndAreSentOnceItIsBack() throws Exception {
    var jdbc =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    jdbc.execute(
        """
        CREATE TABLE outbox (
            id             BIGSERIAL    PRIMARY KEY,
            event_id       UUID         NOT NULL UNIQUE,
            aggregate_type VARCHAR(50)  NOT NULL,
            aggregate_id   VARCHAR(100) NOT NULL,
            event_type     VARCHAR(100) NOT NULL,
            topic          VARCHAR(100) NOT NULL,
            payload        JSONB        NOT NULL,
            created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
            published_at   TIMESTAMPTZ
        )
        """);
    var outbox = new EventOutbox(jdbc, Clock.fixed(NOW, java.time.ZoneOffset.UTC));
    var relay = relay(outbox);

    // Kafka is up: the first event goes straight through
    append(outbox, "item-1");
    relay.relay();
    assertThat(outbox.pendingCount()).isZero();

    // Kafka is down: writing events still works, nothing is lost, nothing is published
    var broker = KAFKA.getContainerId();
    KAFKA.getDockerClient().pauseContainerCmd(broker).exec();
    try {
      append(outbox, "item-2");
      append(outbox, "item-3");
      relay.relay();
      assertThat(outbox.pendingCount()).isEqualTo(2);
    } finally {
      KAFKA.getDockerClient().unpauseContainerCmd(broker).exec();
    }

    // Kafka is back: the backlog drains
    var deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    while (outbox.pendingCount() > 0 && System.nanoTime() < deadline) {
      relay.relay();
    }
    assertThat(outbox.pendingCount()).isZero();
    // At-least-once: a send that timed out may have landed, so an event can arrive twice (the
    // consumers drop the second by event id), but none is lost and the order is kept
    assertThat(keysOnTheTopic().stream().distinct()).containsExactly("item-1", "item-2", "item-3");
  }

  private static void append(EventOutbox outbox, String itemId) {
    var id = UUID.randomUUID();
    outbox.append(
        id,
        TOPIC,
        "inventory",
        itemId,
        InventoryReserved.newBuilder()
            .setEventId(id.toString())
            .setOccurredAt(NOW)
            .setBookingId("b-" + itemId)
            .setItemId(itemId)
            .setQuantity(1)
            .setExpiresAt(NOW)
            .build());
  }

  private static EventOutboxRelay relay(EventOutbox outbox) {
    var events = new EventProperties("mock://outbox-outage", null, null);
    var producer =
        new java.util.HashMap<>(EventKafka.avroProducer(new KafkaProperties(), null, events));
    producer.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    // Give up quickly, so that the outage shows within seconds rather than minutes
    producer.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 3_000);
    producer.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 2_000);
    producer.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2_000);
    var kafka = new KafkaTemplate<String, Object>(new DefaultKafkaProducerFactory<>(producer));
    return new EventOutboxRelay(
        outbox,
        kafka,
        PlatformResilience.withDefaults(),
        new SimpleMeterRegistry(),
        events.outbox());
  }

  private static List<String> keysOnTheTopic() {
    var props =
        Map.<String, Object>of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
            KAFKA.getBootstrapServers(),
            ConsumerConfig.GROUP_ID_CONFIG,
            "outage-check",
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
            "earliest",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
            StringDeserializer.class,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
            ByteArrayDeserializer.class);
    try (var consumer = new KafkaConsumer<String, byte[]>(props)) {
      consumer.subscribe(List.of(TOPIC));
      var keys = new java.util.ArrayList<String>();
      var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (!keys.contains("item-3") && System.nanoTime() < deadline) {
        consumer.poll(Duration.ofMillis(500)).forEach(r -> keys.add(r.key()));
      }
      return keys;
    }
  }
}
