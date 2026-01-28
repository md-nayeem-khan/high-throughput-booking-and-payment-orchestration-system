package com.booking.orchestration.common.events;

import java.util.LinkedHashMap;

import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.kafka.KafkaConnectionDetails;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * What every consumer of the events shares: Avro in, and a failing record retried with growing
 * pauses and then published to {@code <topic>.DLT} and committed, so that one bad record cannot
 * stop its partition. A record that can never work (unreadable, or rejected with an {@link
 * IllegalArgumentException}) goes to the dead-letter topic at once. The dead letter keeps the
 * record's partition, so the DLT needs as many partitions as its topic.
 */
public class EventConsumerSupport implements DisposableBean {

  private final KafkaTemplate<Object, Object> avroDeadLetters;
  private final KafkaTemplate<Object, Object> rawDeadLetters;
  private final ConcurrentKafkaListenerContainerFactory<String, Object> factory;

  public EventConsumerSupport(
      KafkaProperties kafka, KafkaConnectionDetails connection, EventProperties events) {
    var producer = EventKafka.avroProducer(kafka, connection, events);
    avroDeadLetters = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(producer));
    rawDeadLetters =
        new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(EventKafka.bytesProducer(producer)));
    factory = new ConcurrentKafkaListenerContainerFactory<>();
    factory.setConsumerFactory(
        new DefaultKafkaConsumerFactory<>(EventKafka.avroConsumer(kafka, connection, events)));
    factory.setCommonErrorHandler(errorHandler(events.consumer()));
    factory.getContainerProperties().setObservationEnabled(true);
  }

  public ConcurrentKafkaListenerContainerFactory<String, Object> factory() {
    return factory;
  }

  private CommonErrorHandler errorHandler(EventProperties.Consumer settings) {
    // The first template whose value class fits is used: bytes for what could not be read
    var templates = new LinkedHashMap<Class<?>, KafkaOperations<?, ?>>();
    templates.put(byte[].class, rawDeadLetters);
    templates.put(Object.class, avroDeadLetters);
    var recoverer =
        new DeadLetterPublishingRecoverer(
            templates,
            (record, e) ->
                new TopicPartition(EventTopics.deadLetterOf(record.topic()), record.partition()));
    var backoff =
        new ExponentialBackOff(settings.initialBackoff().toMillis(), settings.multiplier());
    backoff.setMaxAttempts(settings.maxAttempts() - 1);
    var handler = new DefaultErrorHandler(recoverer, backoff);
    handler.addNotRetryableExceptions(IllegalArgumentException.class);
    return handler;
  }

  @Override
  public void destroy() {
    avroDeadLetters.destroy();
    rawDeadLetters.destroy();
  }
}
