package com.booking.orchestration.payment.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.booking.orchestration.payment.domain.Payment;
import com.booking.orchestration.payment.domain.PaymentStatus;
import com.booking.orchestration.payment.domain.PaymentTransaction;
import com.booking.orchestration.payment.domain.TransactionStatus;
import com.booking.orchestration.payment.domain.TransactionType;

/** A payment as the API shows it, with the history of its gateway calls. */
public record PaymentView(
    UUID paymentId,
    UUID bookingId,
    String userId,
    Money amount,
    PaymentStatus status,
    String gatewayRef,
    Card card,
    List<Transaction> transactions,
    Instant createdAt,
    Instant updatedAt) {

  public record Money(long amountMinor, String currency) {}

  /** The card's brand and last four digits; null when the provider did not say. */
  public record Card(String brand, String last4) {}

  public record Transaction(
      TransactionType type,
      TransactionStatus status,
      Money amount,
      Map<String, Object> response,
      Instant createdAt,
      Instant completedAt) {

    public Transaction {
      response = response == null ? null : Map.copyOf(response);
    }

    static Transaction of(PaymentTransaction transaction) {
      return new Transaction(
          transaction.getType(),
          transaction.getStatus(),
          new Money(transaction.getAmountMinor(), transaction.getCurrency()),
          transaction.getResponsePayload(),
          transaction.getCreatedAt(),
          transaction.getCompletedAt());
    }
  }

  public PaymentView {
    transactions = List.copyOf(transactions);
  }

  static PaymentView of(Payment payment, List<PaymentTransaction> transactions) {
    return new PaymentView(
        payment.getId(),
        payment.getBookingId(),
        payment.getUserId(),
        new Money(payment.getAmountMinor(), payment.getCurrency()),
        payment.getStatus(),
        payment.getGatewayRef(),
        payment.getCardLast4() == null
            ? null
            : new Card(payment.getCardBrand(), payment.getCardLast4()),
        transactions.stream().map(Transaction::of).toList(),
        payment.getCreatedAt(),
        payment.getUpdatedAt());
  }
}
