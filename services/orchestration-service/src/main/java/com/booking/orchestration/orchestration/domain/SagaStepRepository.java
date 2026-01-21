package com.booking.orchestration.orchestration.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SagaStepRepository extends JpaRepository<SagaStep, UUID> {

  List<SagaStep> findBySagaIdOrderByIssuedAtAscRetryCountAsc(UUID sagaId);

  Optional<SagaStep> findFirstBySagaIdAndStepNameOrderByRetryCountDesc(
      UUID sagaId, String stepName);

  boolean existsBySagaIdAndStepNameAndStatusIn(
      UUID sagaId, String stepName, java.util.Collection<StepStatus> statuses);
}
