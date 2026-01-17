package com.booking.orchestration.booking.web;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** The body of POST /api/v1/bookings. */
record CreateBookingRequest(
    @NotNull @Pattern(
            regexp = "[A-Za-z0-9][A-Za-z0-9._-]{0,99}",
            message = "must be 1-100 letters, digits, '.', '_' or '-'")
        String itemId,
    @NotNull @Positive Integer quantity) {}
