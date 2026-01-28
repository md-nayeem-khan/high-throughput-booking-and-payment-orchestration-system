package com.booking.orchestration.common.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import com.booking.orchestration.common.resilience.PlatformResilience;
import com.booking.orchestration.events.InventoryReleased;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class EventOutboxRelayTest {

  private static final EventOutbox.Pending FIRST = pending(1, "k1");
  private static final EventOutbox.Pending SECOND = pending(2, "k2");

  private final EventOutbox outbox = mock(EventOutbox.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  @SuppressWarnings("unchecked")
  private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);

  private final EventOutboxRelay relay =
      new EventOutboxRelay(
          outbox,
          kafka,
          PlatformResilience.withDefaults(),
          meters,
          new EventProperties.Outbox(true, null, 100, 5));

  private static EventOutbox.Pending pending(long id, String key) {
    var event =
        InventoryReleased.newBuilder()
            .setEventId("e" + id)
            .setOccurredAt(Instant.parse("2026-01-28T12:00:00Z"))
            .setBookingId("b" + id)
            .setItemId("item")
            .setQuantity(1)
            .setReason("RELEASED:COMPENSATION")
            .build();
    return new EventOutbox.Pending(
        id, "topic", key, EventCodec.typeOf(event), EventCodec.toJson(event));
  }

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  private static CompletableFuture<SendResult<String, Object>> sent() {
    return CompletableFuture.completedFuture(null);
  }

  private static CompletableFuture<SendResult<String, Object>> failed() {
    return CompletableFuture.failedFuture(new IllegalStateException("broker down"));
  }

  @Test
  void publishesInOrderAsAvroAndMarksEach() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    when(kafka.send(anyString(), anyString(), any())).thenReturn(sent());

    relay.relay();

    verify(kafka)
        .send(
            org.mockito.ArgumentMatchers.eq("topic"),
            org.mockito.ArgumentMatchers.eq("k1"),
            org.mockito.ArgumentMatchers.isA(InventoryReleased.class));
    verify(outbox).markPublished(1);
    verify(outbox).markPublished(2);
    assertThat(meters.counter("outbox.events", "outcome", "published").count()).isEqualTo(2);
  }

  @Test
  void repeatsASendThatFailedUntilItGoesThrough() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST));
    when(kafka.send(anyString(), anyString(), any())).thenReturn(failed(), failed(), sent());

    relay.relay();

    verify(kafka, times(3)).send(anyString(), anyString(), any());
    verify(outbox).markPublished(1);
  }

  @Test
  void givesUpAfterFiveTriesAndKeepsTheOrder() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    when(kafka.send(anyString(), anyString(), any())).thenReturn(failed());

    relay.relay();

    verify(kafka, times(5)).send(anyString(), anyString(), any());
    verify(kafka, never())
        .send(
            org.mockito.ArgumentMatchers.eq("topic"), org.mockito.ArgumentMatchers.eq("k2"), any());
    verify(outbox, never()).markPublished(1);
    assertThat(meters.counter("outbox.events", "outcome", "failed").count()).isEqualTo(1);
  }

  @Test
  void stopsWhenInterrupted() throws Exception {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    @SuppressWarnings("unchecked")
    CompletableFuture<SendResult<String, Object>> hanging = mock(CompletableFuture.class);
    when(hanging.get(anyLong(), any())).thenThrow(new InterruptedException());
    when(kafka.send(anyString(), anyString(), any())).thenReturn(hanging);

    relay.relay();

    assertThat(Thread.currentThread().isInterrupted()).isTrue();
    verify(kafka, times(1)).send(anyString(), anyString(), any());
    verify(outbox, never()).markPublished(1);
  }

  @Test
  void anUnreadableOutboxRowIsReportedAndTheRelayStops() {
    var broken = new EventOutbox.Pending(3, "topic", "k", "java.lang.String", "{}");
    when(outbox.unpublished(100)).thenReturn(List.of(broken, SECOND));

    relay.relay();

    verify(kafka, never()).send(anyString(), anyString(), any());
    verify(outbox, never()).markPublished(3);
  }

  @Test
  void aDatabaseOutageIsAbsorbed() {
    when(outbox.unpublished(100)).thenThrow(new IllegalStateException("db down"));

    relay.relay();

    verify(kafka, never()).send(anyString(), anyString(), any());
  }

  @Test
  void purgingNeverFails() {
    when(outbox.purgePublished(5)).thenReturn(3).thenThrow(new IllegalStateException("db down"));

    relay.purge();
    relay.purge();

    verify(outbox, times(2)).purgePublished(5);
  }

  @Test
  void closesItsProducerOnShutdown() {
    relay.destroy();

    verify(kafka).destroy();
  }
}
