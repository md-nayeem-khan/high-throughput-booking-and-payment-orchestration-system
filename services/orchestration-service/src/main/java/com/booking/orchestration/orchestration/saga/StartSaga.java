package com.booking.orchestration.orchestration.saga;

import java.util.UUID;

/**
 * What a payment saga needs to know. `paymentToken` is the one-time token of the client; it is
 * dropped from the saga once the payment is authorized.
 */
public record StartSaga(
    UUID bookingId,
    String userId,
    String itemId,
    int quantity,
    long amountMinor,
    String currency,
    String paymentToken,
    String email,
    String phone) {}
