package com.booking.orchestration.booking.web;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The body of POST /api/v1/bookings.
 *
 * @param userId only for partners: the user the booking is made for
 */
record CreateBookingRequest(
    @Schema(example = "concert-2026-front-row")
        @NotNull @Pattern(
            regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,99}",
            message = "must be 1-100 letters, digits, '.', '_' or '-'")
        String itemId,
    @Schema(example = "2") @NotNull @Positive Integer quantity,
    @Schema(description = "Partners only: the user the booking is made for", example = "user-7d1e")
        @Size(min = 1, max = 100)
        String userId) {}
