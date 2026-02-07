package com.booking.orchestration.payment.web;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.common.idempotency.Idempotent;
import com.booking.orchestration.payment.idempotency.IdempotentExecutor;
import com.booking.orchestration.payment.idempotency.StoredResponse;
import com.booking.orchestration.payment.service.PaymentService;
import com.booking.orchestration.payment.service.PaymentService.Authorization;
import com.booking.orchestration.payment.service.PaymentView;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Internal API, for the orchestrator: the gateway does not route it. A `202` means the payment
 * gateway has not decided yet; repeat the request with the same Idempotency-Key to go on.
 */
@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
@Tag(name = "Payments")
class PaymentController {

  private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
  private static final String PROBLEM = MediaType.APPLICATION_PROBLEM_JSON_VALUE;

  private final PaymentService payments;
  private final IdempotentExecutor idempotent;

  @PostMapping
  @Idempotent
  @Operation(summary = "Authorize a payment for a booking (phase one)")
  @ApiResponse(responseCode = "201", description = "Decided: AUTHORIZED or DECLINED")
  @ApiResponse(responseCode = "202", description = "AUTH_UNKNOWN: the gateway has not said; repeat")
  @ApiResponse(
      responseCode = "409",
      description = "PAYMENT_IN_PROGRESS, INVALID_STATE, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "422",
      description = "IDEMPOTENCY_KEY_MISMATCH",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> authorize(
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      @Valid @RequestBody AuthorizePaymentRequest body,
      HttpServletRequest request) {
    var response =
        idempotent.execute(
            request,
            PaymentService.authorizeScope(body.userId()),
            key,
            String.join(
                "\n",
                "authorize",
                body.bookingId().toString(),
                body.userId(),
                Long.toString(body.amountMinor()),
                body.currency(),
                body.paymentToken()),
            UUID.randomUUID(),
            id ->
                payments.authorize(
                    id,
                    key,
                    new Authorization(
                        body.bookingId(),
                        body.userId(),
                        body.amountMinor(),
                        body.currency(),
                        body.paymentToken())));
    var result = toResponse(response);
    // A replay carries the id of the first request, not the one just drawn
    return ResponseEntity.status(response.status())
        .headers(result.getHeaders())
        .location(URI.create("/api/v1/payments/" + payments.idIn(response.body())))
        .body(result.getBody());
  }

  @PostMapping("/{id}/capture")
  @Idempotent
  @Operation(summary = "Capture an authorized payment (phase two)")
  @ApiResponse(responseCode = "200", description = "CAPTURED, or FAILED if the gateway refused")
  @ApiResponse(responseCode = "202", description = "CAPTURING: the gateway has not said; repeat")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> capture(
      @PathVariable("id") UUID id,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      HttpServletRequest request) {
    return toResponse(
        idempotent.execute(
            request,
            PaymentService.scopeOf(id),
            key,
            "capture\n" + id,
            id,
            paymentId -> payments.capture(paymentId, key)));
  }

  @PostMapping("/{id}/void")
  @Idempotent
  @Operation(summary = "Void an authorization that will not be captured")
  @ApiResponse(responseCode = "200", description = "VOIDED")
  @ApiResponse(responseCode = "202", description = "Not yet voided at the gateway; repeat")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> voidPayment(
      @PathVariable("id") UUID id,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      HttpServletRequest request) {
    return toResponse(
        idempotent.execute(
            request,
            PaymentService.scopeOf(id),
            key,
            "void\n" + id,
            id,
            paymentId -> payments.voidPayment(paymentId, key)));
  }

  @PostMapping("/{id}/refund")
  @Idempotent
  @Operation(summary = "Give back the money of a captured payment")
  @ApiResponse(responseCode = "200", description = "REFUNDED")
  @ApiResponse(responseCode = "202", description = "Not yet refunded at the gateway; repeat")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> refund(
      @PathVariable("id") UUID id,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      HttpServletRequest request) {
    return toResponse(
        idempotent.execute(
            request,
            PaymentService.scopeOf(id),
            key,
            "refund\n" + id,
            id,
            paymentId -> payments.refund(paymentId, key)));
  }

  @GetMapping("/{id}")
  @Operation(summary = "Get a payment with the history of its gateway calls")
  @ApiResponse(responseCode = "200", description = "The payment")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  PaymentView get(@PathVariable("id") UUID id) {
    return payments.get(id);
  }

  @GetMapping
  @Operation(summary = "List the payment attempts of a booking, newest first")
  List<PaymentView> forBooking(@RequestParam("bookingId") UUID bookingId) {
    return payments.forBooking(bookingId);
  }

  private static ResponseEntity<String> toResponse(StoredResponse stored) {
    var failed = stored.status() >= HttpStatus.BAD_REQUEST.value();
    var response =
        ResponseEntity.status(stored.status())
            .contentType(failed ? MediaType.APPLICATION_PROBLEM_JSON : MediaType.APPLICATION_JSON);
    if (stored.replayed()) {
      response.header("Idempotent-Replay", "true");
    }
    return response.body(stored.body());
  }
}
