package com.booking.orchestration.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import io.micrometer.tracing.Tracer;

/** A record sent while a trace is open carries it to whoever reads the record. */
@SpringBootTest
@AutoConfigureObservability
@TestPropertySource(
    properties = {
      "notification.email.provider=log",
      "notification.sms.provider=log",
      "platform.events.schema-registry-url=mock://kafka-tracing",
      // Nothing listens here: the spans are simply dropped
      "management.otlp.tracing.endpoint=http://localhost:1/v1/traces"
    })
class KafkaTracingIT {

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

  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired Tracer tracer;

  @Test
  void theRecordCarriesTheTraceContextOfTheSender() throws Exception {
    var topic = "trace-demo-" + UUID.randomUUID();
    var span = tracer.nextSpan().name("sender").start();
    try (var ignored = tracer.withSpan(span)) {
      kafka.send(topic, "k", "payload").get();
    } finally {
      span.end();
    }

    var record = readOne(topic);

    var header = record.headers().lastHeader("traceparent");
    assertThat(header).isNotNull();
    assertThat(new String(header.value())).contains(span.context().traceId());
  }

  private static ConsumerRecord<String, String> readOne(String topic) {
    var config = new HashMap<String, Object>();
    config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
    config.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
    config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
    try (var consumer = new KafkaConsumer<String, String>(config)) {
      consumer.subscribe(List.of(topic));
      var found = new AtomicReference<ConsumerRecord<String, String>>();
      await()
          .atMost(Duration.ofSeconds(60))
          .until(
              () -> {
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                  found.set(record);
                }
                return found.get() != null;
              });
      return found.get();
    }
  }
}
