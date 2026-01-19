package com.booking.orchestration.payment.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {

  List<PaymentTransaction> findByPaymentIdOrderByCreatedAtAscTypeAsc(UUID paymentId);

  Optional<PaymentTransaction> findByPaymentIdAndType(UUID paymentId, TransactionType type);
}
