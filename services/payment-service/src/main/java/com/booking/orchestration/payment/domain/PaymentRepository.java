package com.booking.orchestration.payment.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

  List<Payment> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);

  /** The attempt that is still going, if any: what uq_payments_active allows one of. */
  Optional<Payment> findFirstByBookingIdAndStatusNotIn(
      UUID bookingId, Collection<PaymentStatus> finished);

  boolean existsByBookingIdAndStatus(UUID bookingId, PaymentStatus status);

  /**
   * Captured payments that last changed before `before`, in (updated_at, id) order, after the one
   * that changed at `afterUpdatedAt` with `afterId` (a keyset page: idx_payments_captured).
   */
  @Query(
      value =
          "SELECT * FROM payments WHERE status = 'CAPTURED' AND updated_at < :before"
              + " AND (updated_at, id) > (:afterUpdatedAt, :afterId)"
              + " ORDER BY updated_at, id LIMIT :limit",
      nativeQuery = true)
  List<Payment> findCapturedAfter(
      @Param("before") Instant before,
      @Param("afterUpdatedAt") Instant afterUpdatedAt,
      @Param("afterId") UUID afterId,
      @Param("limit") int limit);
}
