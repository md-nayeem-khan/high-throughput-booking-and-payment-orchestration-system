package com.booking.orchestration.orchestration.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One attempt at a step, or one compensation. `retryCount` numbers the attempts at the same step,
 * and `commandId` is the key the participant deduplicates on: the same for every attempt.
 */
@Entity
@Table(name = "saga_steps")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SagaStep {

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID sagaId;

  @Column(nullable = false, updatable = false)
  private String stepName;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private StepStatus status;

  @Column(nullable = false, updatable = false)
  private UUID commandId;

  @Getter(AccessLevel.NONE)
  @JdbcTypeCode(SqlTypes.JSON)
  private Map<String, Object> replyPayload;

  @Column(nullable = false, updatable = false)
  private int retryCount;

  @Column(nullable = false, updatable = false)
  private Instant issuedAt;

  private Instant completedAt;

  @Column(length = 500)
  private String error;

  public static SagaStep issue(UUID sagaId, String stepName, int attempt, Instant now) {
    var step = new SagaStep();
    step.id = UUID.randomUUID();
    step.sagaId = sagaId;
    step.stepName = stepName;
    step.status = StepStatus.ISSUED;
    step.commandId = UUID.randomUUID();
    step.retryCount = attempt;
    step.issuedAt = now.truncatedTo(ChronoUnit.MICROS);
    return step;
  }

  public Map<String, Object> getReplyPayload() {
    return replyPayload == null ? Map.of() : Map.copyOf(replyPayload);
  }

  public void complete(StepStatus outcome, Map<String, Object> reply, String error, Instant now) {
    this.status = outcome;
    this.replyPayload = reply == null ? null : Map.copyOf(reply);
    this.error = error == null || error.length() <= 500 ? error : error.substring(0, 500);
    this.completedAt = now.truncatedTo(ChronoUnit.MICROS);
  }
}
