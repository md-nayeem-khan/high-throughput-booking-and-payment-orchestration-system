package com.booking.orchestration.booking.web;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.booking.domain.StatusReason;
import com.booking.orchestration.booking.service.BookingService;
import com.booking.orchestration.booking.service.BookingView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Internal API, for the payment saga: the gateway does not route it and it takes no token (only
 * other services can reach it; SA1: mTLS in the mesh). The writes are idempotent.
 */
@RestController
@RequestMapping("/api/v1/internal/bookings/{id}")
@RequiredArgsConstructor
@SecurityRequirements
@Tag(
    name = "Internal bookings",
    description = "Internal: for the payment saga; not routed by the gateway, no token")
class InternalBookingController {

  private static final String PROBLEM = "application/problem+json";

  private final BookingService bookings;

  /** What the reconciliation of orphaned payments needs: the booking's status and item. */
  @GetMapping
  @Operation(summary = "Read a booking by id (reconciliation)")
  @ApiResponse(responseCode = "200", description = "The booking")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  BookingView find(@PathVariable("id") UUID id) {
    return BookingView.of(bookings.find(id));
  }

  @PostMapping("/confirm")
  @Operation(summary = "Mark the booking as paid for (saga step ConfirmBooking)")
  @ApiResponse(responseCode = "200", description = "Confirmed, also when already confirmed")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE: not awaiting payment",
      content = @Content(mediaType = PROBLEM))
  BookingView confirm(@PathVariable("id") UUID id) {
    return BookingView.of(bookings.confirm(id));
  }

  /** Compensation: the booking cannot be paid, so its hold ends and the inventory is released. */
  @PostMapping("/expire")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @Operation(summary = "End an unpaid booking (saga compensation)")
  @ApiResponse(responseCode = "204", description = "Expired, its hold released")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE: already paid for",
      content = @Content(mediaType = PROBLEM))
  void expire(@PathVariable("id") UUID id) {
    bookings.expire(id, StatusReason.PAYMENT_ATTEMPTS_EXHAUSTED);
  }
}
