package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;

class EventKafkaTest {

  private final EventProperties events = new EventProperties("mock://kafka-test", null, null);

  @Test
  void theProducerIsIdempotentAndWaitsForEveryReplica() {
    var props = EventKafka.avroProducer(new KafkaProperties(), null, events);

    assertThat(props)
        .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)
        .containsEntry(ProducerConfig.ACKS_CONFIG, "all")
        .containsEntry(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5)
        .containsEntry("schema.registry.url", "mock://kafka-test");
  }

  @Test
  void theBrokersOfTheConnectionDetailsWinOverTheProperties() {
    var connection = mock(KafkaConnectionDetails.class);
    when(connection.getProducerBootstrapServers()).thenReturn(java.util.List.of("broker:1"));
    when(connection.getConsumerBootstrapServers()).thenReturn(java.util.List.of("broker:2"));

    assertThat(EventKafka.avroProducer(new KafkaProperties(), connection, events))
        .containsEntry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, java.util.List.of("broker:1"));
    assertThat(EventKafka.avroConsumer(new KafkaProperties(), connection, events))
        .containsEntry(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, java.util.List.of("broker:2"));
  }

  @Test
  void deadLettersOfUnreadableRecordsAreSentAsTheyCame() {
    var avro = EventKafka.avroProducer(new KafkaProperties(), null, events);

    assertThat(EventKafka.bytesProducer(avro))
        .containsEntry(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
  }

  @Test
  void theConsumerCommitsByItselfNeverAndReadsFromTheStart() {
    assertThat(EventKafka.avroConsumer(new KafkaProperties(), null, events))
        .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
        .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
  }

  @Test
  void theConsumerSupportBuildsItsFactoryWithoutABroker() {
    var support =
        new EventConsumerSupport(
            new KafkaProperties(),
            null,
            new EventProperties(
                "mock://kafka-test",
                null,
                new EventProperties.Consumer(true, 3, Duration.ofMillis(10), 2.0)));

    assertThat(support.factory().getContainerProperties().isObservationEnabled()).isTrue();
    support.destroy();
  }

  @Test
  void settingsFallBackToTheirDefaults() {
    var defaults = new EventProperties(null, null, null);

    assertThat(defaults.schemaRegistryUrl()).startsWith("http://");
    assertThat(defaults.outbox().enabled()).isFalse();
    assertThat(defaults.outbox().interval()).isEqualTo(Duration.ofMillis(500));
    assertThat(defaults.consumer().maxAttempts()).isEqualTo(4);
    assertThat(new EventProperties.Outbox(true, null, 10, 5).interval())
        .isEqualTo(Duration.ofMillis(500));
    assertThat(new EventProperties.Consumer(true, 3, null, 2.0).initialBackoff())
        .isEqualTo(Duration.ofSeconds(1));
    assertThat(EventTopics.deadLetterOf(EventTopics.BOOKING)).isEqualTo("booking-events.DLT");
  }
}
