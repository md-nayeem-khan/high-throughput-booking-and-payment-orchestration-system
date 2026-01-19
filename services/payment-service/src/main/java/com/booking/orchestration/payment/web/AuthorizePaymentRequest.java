package com.booking.orchestration.payment.web;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * @param paymentToken the one-time token of the client-side tokenization; never card data
 */
public record AuthorizePaymentRequest(
    @NotNull UUID bookingId,
    @NotBlank @Size(max = 100) String userId,
    @Positive long amountMinor,
    @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
    @NotBlank @Size(max = 255) String paymentToken) {}
