package com.booking.orchestration.payment.domain;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

  List<Payment> findByBookingIdOrderByCreatedAtDesc(UUID bookingId);

  /** The attempt that is still going, if any: what uq_payments_active allows one of. */
  Optional<Payment> findFirstByBookingIdAndStatusNotIn(
      UUID bookingId, Collection<PaymentStatus> finished);

  boolean existsByBookingIdAndStatus(UUID bookingId, PaymentStatus status);
}
