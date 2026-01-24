package com.booking.orchestration.orchestration.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import com.booking.orchestration.common.resilience.PlatformResilience;

class OutboxRelayTest {

  private static final Outbox.Pending FIRST = new Outbox.Pending(1, "topic", "k1", "one");
  private static final Outbox.Pending SECOND = new Outbox.Pending(2, "topic", "k2", "two");

  private final Outbox outbox = mock(Outbox.class);

  @SuppressWarnings("unchecked")
  private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

  private final OutboxRelay relay =
      new OutboxRelay(outbox, kafka, PlatformResilience.withDefaults());

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  private static CompletableFuture<SendResult<String, String>> sent() {
    return CompletableFuture.completedFuture(null);
  }

  private static CompletableFuture<SendResult<String, String>> failed() {
    return CompletableFuture.failedFuture(new IllegalStateException("broker down"));
  }

  @Test
  void publishesInOrderAndMarksEach() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    when(kafka.send(anyString(), anyString(), anyString())).thenReturn(sent());

    relay.relay();

    verify(outbox).markPublished(1);
    verify(outbox).markPublished(2);
  }

  @Test
  void repeatsASendThatFailedUntilItGoesThrough() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST));
    when(kafka.send("topic", "k1", "one")).thenReturn(failed(), failed(), sent());

    relay.relay();

    verify(kafka, times(3)).send("topic", "k1", "one");
    verify(outbox).markPublished(1);
  }

  @Test
  void givesUpAfterFiveTriesAndKeepsTheOrder() {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    when(kafka.send(anyString(), anyString(), anyString())).thenReturn(failed());

    relay.relay();

    verify(kafka, times(5)).send("topic", "k1", "one");
    verify(kafka, never()).send("topic", "k2", "two");
    verify(outbox, never()).markPublished(1);
  }

  @Test
  void stopsWhenInterrupted() throws Exception {
    when(outbox.unpublished(100)).thenReturn(List.of(FIRST, SECOND));
    @SuppressWarnings("unchecked")
    CompletableFuture<SendResult<String, String>> hanging = mock(CompletableFuture.class);
    when(hanging.get(anyLong(), any())).thenThrow(new InterruptedException());
    when(kafka.send(anyString(), anyString(), anyString())).thenReturn(hanging);

    relay.relay();

    assertThat(Thread.currentThread().isInterrupted()).isTrue();
    verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    verify(outbox, never()).markPublished(1);
  }
}
