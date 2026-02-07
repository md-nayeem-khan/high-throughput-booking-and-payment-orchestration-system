package com.booking.orchestration.payment.web;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * @param paymentToken the one-time token of the client-side tokenization; never card data
 */
public record AuthorizePaymentRequest(
    @Schema(example = "0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90") @NotNull UUID bookingId,
    @Schema(example = "user-7d1e") @NotBlank @Size(max = 100) String userId,
    @Schema(description = "Integer minor units", example = "25800") @Positive long amountMinor,
    @Schema(example = "USD") @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
    @Schema(
            description = "The provider's one-time token; card data is never accepted",
            example = "tok_visa_4242")
        @NotBlank
        @Size(max = 255)
        String paymentToken) {}
