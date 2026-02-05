package com.booking.orchestration.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.booking.orchestration.events.NotificationRequested;
import com.booking.orchestration.notification.channel.ChannelSender;
import com.booking.orchestration.notification.domain.Channel;
import com.booking.orchestration.notification.service.NotificationService;

import io.confluent.kafka.serializers.KafkaAvroSerializer;

/** Kafka in, notifications out, on a real Postgres and a real Kafka. */
@SpringBootTest
@AutoConfigureObservability(tracing = false)
@TestPropertySource(
    properties = {
      "notification.email.provider=test",
      "notification.sms.provider=test",
      "notification.retry.initial-backoff=1ms",
      "notification.retry.multiplier=1",
      "spring.kafka.consumer.properties.max.poll.interval.ms=60000",
      "platform.events.schema-registry-url=mock://notification-flow",
      "platform.events.consumer.initial-backoff=10ms",
      "platform.events.consumer.multiplier=1",
      "platform.encryption.keys.it=ZmllbGQtZW5jcnlwdGlvbi10ZXN0LWtleS0zMi1ieXQ="
    })
class NotificationFlowIT {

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

  /** E-mail fails twice and then works; SMS never works. */
  static final AtomicInteger EMAIL_CALLS = new AtomicInteger();

  static final List<String> SENT = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class Senders {

    @Bean
    ChannelSender testEmail() {
      return new ChannelSender() {
        public Channel channel() {
          return Channel.EMAIL;
        }

        public String provider() {
          return "test-email";
        }

        public String send(String recipient, String subject, String body) {
          if (EMAIL_CALLS.incrementAndGet() <= 2) {
            throw new IllegalStateException("provider is down");
          }
          SENT.add(recipient + "|" + subject);
          return "msg-1";
        }
      };
    }

    @Bean
    ChannelSender testSms() {
      return new ChannelSender() {
        public Channel channel() {
          return Channel.SMS;
        }

        public String provider() {
          return "test-sms";
        }

        public String send(String recipient, String subject, String body) {
          throw new IllegalStateException("provider rejects every message");
        }
      };
    }
  }

  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired JdbcTemplate jdbc;
  @Autowired NotificationService service;

  private static NotificationRequested event(UUID eventId, UUID bookingId, String type) {
    return NotificationRequested.newBuilder()
        .setEventId(eventId.toString())
        .setOccurredAt(Instant.now())
        .setNotificationType(type)
        .setSagaId(UUID.randomUUID().toString())
        .setBookingId(bookingId.toString())
        .setUserId("u1")
        .setItemId("item-1")
        .setQuantity(2)
        .setAmountMinor(25_800L)
        .setCurrency("USD")
        .setEmail("u1@example.com")
        .setPhone("+15550100")
        .build();
  }

  /** A producer of Avro events, as the saga's relay is. */
  private static KafkaTemplate<String, Object> avro() {
    var config = new HashMap<String, Object>();
    config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
    config.put("schema.registry.url", "mock://notification-flow");
    return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config));
  }

  private int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  @Test
  void aConfirmedBookingIsMailedAfterRetriesAndTheFailedTextGoesToTheDeadLetterTopic()
      throws Exception {
    var eventId = UUID.randomUUID();
    var bookingId = UUID.randomUUID();

    var events = avro();
    events
        .send(
            "notification-requests",
            bookingId.toString(),
            event(eventId, bookingId, "BookingConfirmed"))
        .get();
    // The same event again: Kafka delivers at least once
    events
        .send(
            "notification-requests",
            bookingId.toString(),
            event(eventId, bookingId, "BookingConfirmed"))
        .get();

    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(
                        jdbc.queryForList(
                            "SELECT channel || ':' || status FROM notifications WHERE event_id = ?"
                                + " ORDER BY channel",
                            String.class,
                            eventId))
                    .containsExactly("EMAIL:SENT", "SMS:FAILED"));

    // One notification per channel, however often the event came
    assertThat(count("SELECT count(*) FROM notifications WHERE event_id = ?", eventId))
        .isEqualTo(2);
    assertThat(count("SELECT count(*) FROM processed_events WHERE event_id = ?", eventId))
        .isEqualTo(1);
    // The e-mail took three attempts, the text three failures: every attempt is logged
    assertThat(
            jdbc.queryForList(
                "SELECT l.outcome FROM notification_log l JOIN notifications n ON n.id = l.notification_id"
                    + " WHERE n.event_id = ? AND n.channel = 'EMAIL' ORDER BY l.attempt",
                String.class,
                eventId))
        .containsExactly("FAILED", "FAILED", "SUCCESS");
    assertThat(
            count(
                "SELECT count(*) FROM notification_log l JOIN notifications n ON n.id = l.notification_id"
                    + " WHERE n.event_id = ? AND n.channel = 'SMS'",
                eventId))
        .isEqualTo(3);
    assertThat(SENT).anyMatch(s -> s.startsWith("u1@example.com|Your booking " + bookingId));
    // Sent to the address, stored encrypted
    assertThat(
            jdbc.queryForList(
                "SELECT recipient FROM notifications WHERE event_id = ?", String.class, eventId))
        .allSatisfy(stored -> assertThat(stored).startsWith("enc:it:").doesNotContain("u1@"));

    var deadLetter = readOne("notifications.DLT", eventId.toString());
    assertThat(deadLetter).contains("SMS").contains("provider rejects every message");
  }

  @Test
  void anUnreadableMessageGoesToTheDeadLetterTopicOfItsTopic() throws Exception {
    var marker = "not-json-" + UUID.randomUUID();

    kafka.send("notification-requests", "k", marker).get();

    assertThat(readOne("notification-requests.DLT", marker)).isEqualTo(marker);
  }

  @Test
  void anEventWithoutContactDetailsIsRecordedAndNobodyIsTold() {
    var eventId = UUID.randomUUID();
    var bookingId = UUID.randomUUID();
    var event =
        NotificationRequested.newBuilder(event(eventId, bookingId, "PaymentFailed"))
            .setEmail(null)
            .setPhone(null)
            .build();

    assertThat(service.accept(event)).isEmpty();
    assertThat(service.accept(event)).isEmpty();

    assertThat(count("SELECT count(*) FROM processed_events WHERE event_id = ?", eventId))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM notifications WHERE event_id = ?", eventId)).isZero();
  }

  /** The first record of `topic` that contains `needle`. */
  private static String readOne(String topic, String needle) {
    var config = new HashMap<String, Object>();
    config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
    config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    try (var consumer = new KafkaConsumer<String, String>(config)) {
      consumer.subscribe(List.of(topic));
      var found = new java.util.concurrent.atomic.AtomicReference<String>();
      await()
          .atMost(Duration.ofSeconds(60))
          .until(
              () -> {
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                  if (record.value().contains(needle)) {
                    found.set(record.value());
                  }
                }
                return found.get() != null;
              });
      return found.get();
    }
  }
}
