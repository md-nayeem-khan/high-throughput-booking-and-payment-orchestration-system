package com.booking.orchestration.orchestration.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface SagaInstanceRepository extends JpaRepository<SagaInstance, UUID> {

  Optional<SagaInstance> findFirstByBookingIdAndStatusNotIn(
      UUID bookingId, Collection<SagaStatus> statuses);

  List<SagaInstance> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);

  /** The sagas nobody is working on: unfinished and due, oldest first. */
  @Query(
      "select s from SagaInstance s where s.status in :statuses and s.nextActionAt <= :now"
          + " order by s.nextActionAt")
  List<SagaInstance> findDue(Collection<SagaStatus> statuses, Instant now, Pageable page);

  /** Unfinished sagas that have not moved since `cutoff`, whether or not they are due. */
  @Query(
      "select s from SagaInstance s where s.status in :statuses and s.updatedAt <= :cutoff"
          + " order by s.updatedAt")
  List<SagaInstance> findStale(Collection<SagaStatus> statuses, Instant cutoff, Pageable page);

  long countByStatus(SagaStatus status);

  long countByStatusNotIn(Collection<SagaStatus> statuses);
}
