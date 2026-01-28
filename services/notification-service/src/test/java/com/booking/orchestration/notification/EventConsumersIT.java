package com.booking.orchestration.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.UUID;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.booking.orchestration.events.BookingConfirmed;
import com.booking.orchestration.events.InventoryReserved;
import com.booking.orchestration.events.PaymentCaptured;

import io.confluent.kafka.serializers.KafkaAvroSerializer;

/** The audit and analytics consumers, on a real Kafka and Postgres. */
@SpringBootTest
@AutoConfigureObservability(tracing = false)
@TestPropertySource(
    properties = {
      "platform.events.schema-registry-url=mock://event-consumers",
      "platform.events.consumer.initial-backoff=10ms",
      "platform.events.consumer.multiplier=1"
    })
class EventConsumersIT {

  @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  @ServiceConnection
  static final KafkaContainer KAFKA =
      new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"))
          .withStartupTimeout(Duration.ofMinutes(5));

  static {
    POSTGRES.start();
    KAFKA.start();
  }

  @Autowired JdbcTemplate jdbc;

  private static KafkaTemplate<String, Object> avro() {
    var config = new HashMap<String, Object>();
    config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
    config.put("schema.registry.url", "mock://event-consumers");
    return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config));
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  @Test
  void everyDomainEventIsAuditedAndCountedOnceHoweverOftenItIsDelivered() throws Exception {
    var bookingId = UUID.randomUUID().toString();
    var confirmedId = UUID.randomUUID();
    var captured =
        PaymentCaptured.newBuilder()
            .setEventId(UUID.randomUUID().toString())
            .setOccurredAt(Instant.parse("2026-01-28T10:00:00Z"))
            .setPaymentId(UUID.randomUUID().toString())
            .setBookingId(bookingId)
            .setUserId("u1")
            .setAmountMinor(25_800)
            .setCurrency("USD")
            .build();
    var confirmed =
        BookingConfirmed.newBuilder()
            .setEventId(confirmedId.toString())
            .setOccurredAt(Instant.parse("2026-01-28T10:00:01Z"))
            .setBookingId(bookingId)
            .setUserId("u1")
            .setItemId("item-1")
            .setQuantity(2)
            .setAmountMinor(25_800L)
            .setCurrency("USD")
            .build();
    var reserved =
        InventoryReserved.newBuilder()
            .setEventId(UUID.randomUUID().toString())
            .setOccurredAt(Instant.parse("2026-01-28T09:59:00Z"))
            .setBookingId(bookingId)
            .setItemId("item-1")
            .setQuantity(2)
            .setExpiresAt(Instant.parse("2026-01-28T10:05:00Z"))
            .build();

    var events = avro();
    events.send("inventory-events", "item-1", reserved).get();
    events.send("payment-events", bookingId, captured).get();
    events.send("booking-events", bookingId, confirmed).get();
    // Kafka delivers at least once
    events.send("booking-events", bookingId, confirmed).get();

    await()
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(count("SELECT count(*) FROM audit_log WHERE record_key = ?", bookingId))
                  .isEqualTo(2);
              assertThat(
                      count(
                          "SELECT events FROM event_stats WHERE day = '2026-01-28'"
                              + " AND event_type = 'BookingConfirmed'"))
                  .isEqualTo(1);
              assertThat(
                      count(
                          "SELECT count(*) FROM audit_log WHERE event_id = ?::uuid",
                          confirmedId.toString()))
                  .isEqualTo(1);
              assertThat(
                      jdbc.queryForObject(
                          "SELECT amount_minor FROM event_stats WHERE day = '2026-01-28'"
                              + " AND event_type = 'PaymentCaptured'",
                          Long.class))
                  .isEqualTo(25_800L);
              assertThat(
                      jdbc.queryForObject(
                          "SELECT payload ->> 'userId' FROM audit_log WHERE event_id = ?::uuid",
                          String.class,
                          confirmedId.toString()))
                  .isEqualTo("u1");
              assertThat(
                      count(
                          "SELECT count(*) FROM event_stats WHERE event_type = 'InventoryReserved'"))
                  .isEqualTo(1);
            });
  }
}
