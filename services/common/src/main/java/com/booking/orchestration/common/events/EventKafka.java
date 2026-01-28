package com.booking.orchestration.common.events;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;

import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;

/**
 * Kafka client settings of the events. The broker addresses come from the connection details when
 * there are some (Testcontainers, Docker Compose), as they do for Spring Boot's own clients.
 */
final class EventKafka {

  private EventKafka() {}

  /**
   * An idempotent producer that waits for every in-sync replica: a retry cannot duplicate or
   * reorder a record, and an acknowledged one survives the loss of a broker. A send gives up after
   * 30 s rather than 2 minutes, and never blocks longer than 5 s for metadata.
   */
  @SuppressWarnings("deprecation")
  static Map<String, Object> avroProducer(
      KafkaProperties kafka, KafkaConnectionDetails connection, EventProperties events) {
    var props = new HashMap<String, Object>(kafka.buildProducerProperties());
    if (connection != null) {
      props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, connection.getProducerBootstrapServers());
    }
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
    props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
    props.put(ProducerConfig.ACKS_CONFIG, "all");
    props.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
    props.put(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE);
    props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000);
    props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000);
    props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000);
    props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
    props.put(
        AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, events.schemaRegistryUrl());
    return props;
  }

  /** For dead letters whose value could not be read: the bytes are passed on as they came. */
  static Map<String, Object> bytesProducer(Map<String, Object> avroProducer) {
    var props = new HashMap<>(avroProducer);
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
    return props;
  }

  /** Reads Avro into the generated classes; a record that cannot be read does not stop the loop. */
  @SuppressWarnings("deprecation")
  static Map<String, Object> avroConsumer(
      KafkaProperties kafka, KafkaConnectionDetails connection, EventProperties events) {
    var props = new HashMap<String, Object>(kafka.buildConsumerProperties());
    if (connection != null) {
      props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, connection.getConsumerBootstrapServers());
    }
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
    props.put(ErrorHandlingDeserializer.KEY_DESERIALIZER_CLASS, StringDeserializer.class);
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
    props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, KafkaAvroDeserializer.class);
    props.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
    props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    props.put(
        AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, events.schemaRegistryUrl());
    return props;
  }
}
