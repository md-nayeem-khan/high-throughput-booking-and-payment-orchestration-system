package com.booking.orchestration.booking.web;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.booking.domain.StatusReason;
import com.booking.orchestration.booking.service.BookingService;
import com.booking.orchestration.booking.service.BookingView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Internal API, for the payment saga: the gateway does not route it and it takes no token (only
 * other services can reach it; SA1: mTLS in the mesh). Both calls are idempotent.
 */
@RestController
@RequestMapping("/api/v1/internal/bookings/{id}")
@RequiredArgsConstructor
@Tag(name = "Internal bookings")
class InternalBookingController {

  private final BookingService bookings;

  @PostMapping("/confirm")
  @Operation(summary = "Mark the booking as paid for (saga step ConfirmBooking)")
  BookingView confirm(@PathVariable("id") UUID id) {
    return BookingView.of(bookings.confirm(id));
  }

  /** Compensation: the booking cannot be paid, so its hold ends and the inventory is released. */
  @PostMapping("/expire")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Operation(summary = "End an unpaid booking (saga compensation)")
  void expire(@PathVariable("id") UUID id) {
    bookings.expire(id, StatusReason.PAYMENT_ATTEMPTS_EXHAUSTED);
  }
}
