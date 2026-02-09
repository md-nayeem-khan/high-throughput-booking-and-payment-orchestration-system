package com.booking.orchestration.payment.web;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.payment.service.PaymentService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Internal API, for the reconciliation of orphaned payments: the gateway does not route it and it
 * takes no token (only other services can reach it; SA1: mTLS in the mesh).
 */
@RestController
@RequestMapping("/api/v1/internal/payments")
@RequiredArgsConstructor
@Tag(name = "Internal payments")
class InternalPaymentController {

  private static final int MAX = 500;

  /** A captured payment, as the reconciliation needs it. */
  record Captured(
      UUID paymentId, UUID bookingId, long amountMinor, String currency, Instant updatedAt) {}

  private final PaymentService payments;

  @GetMapping("/captured")
  @Operation(
      summary = "Payments captured more than `olderThan` ago, oldest first",
      description =
          "In (updatedAt, paymentId) order. To read the next page, pass the last payment's"
              + " `updatedAt` as `afterUpdatedAt` and its `paymentId` as `afterId`; without them"
              + " the list starts at the oldest.")
  @ApiResponse(responseCode = "200", description = "At most `limit` payments (at most 500)")
  @ApiResponse(
      responseCode = "400",
      description = "`afterUpdatedAt` and `afterId` must be given together",
      content = @Content)
  ResponseEntity<List<Captured>> captured(
      @RequestParam(name = "olderThan", defaultValue = "PT2M") Duration olderThan,
      @RequestParam(name = "limit", defaultValue = "100") int limit,
      @RequestParam(name = "afterUpdatedAt", required = false) Instant afterUpdatedAt,
      @RequestParam(name = "afterId", required = false) UUID afterId) {
    if ((afterUpdatedAt == null) != (afterId == null)) {
      return ResponseEntity.badRequest().build();
    }
    var cursor =
        afterId == null
            ? PaymentService.CapturedCursor.START
            : new PaymentService.CapturedCursor(afterUpdatedAt, afterId);
    return ResponseEntity.ok(
        payments.capturedBefore(olderThan, cursor, Math.max(1, Math.min(limit, MAX))).stream()
            .map(
                p ->
                    new Captured(
                        p.getId(),
                        p.getBookingId(),
                        p.getAmountMinor(),
                        p.getCurrency(),
                        p.getUpdatedAt()))
            .toList());
  }
}
