package com.booking.orchestration.booking.web;

import java.net.URI;
import java.security.Principal;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.HttpHeaders;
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

import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.booking.domain.PaymentStatus;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.idempotency.IdempotentExecutor;
import com.booking.orchestration.booking.idempotency.StoredResponse;
import com.booking.orchestration.booking.service.BookingService;
import com.booking.orchestration.booking.service.BookingView;
import com.booking.orchestration.common.idempotency.Idempotent;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/bookings")
@RequiredArgsConstructor
@Tag(name = "Bookings")
class BookingController {

  private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
  private static final String PROBLEM = MediaType.APPLICATION_PROBLEM_JSON_VALUE;

  private final BookingService bookings;
  private final IdempotentExecutor idempotent;

  @PostMapping
  @Idempotent
  @Operation(summary = "Hold inventory and create a booking awaiting payment")
  @ApiResponse(
      responseCode = "201",
      description = "Held",
      content = @Content(schema = @Schema(implementation = BookingView.class)))
  @ApiResponse(
      responseCode = "202",
      description = "Queued: inventory is unreachable; the hold is made when it returns",
      content = @Content(schema = @Schema(implementation = BookingView.class)))
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED, IDEMPOTENCY_KEY_REQUIRED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: no such item",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "SOLD_OUT, HOLD_LIMIT_EXCEEDED, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "422",
      description = "IDEMPOTENCY_KEY_MISMATCH",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> create(
      Principal user,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      @Valid @RequestBody CreateBookingRequest body,
      HttpServletRequest request) {
    var response =
        idempotent.execute(
            request,
            user.getName(),
            key,
            "create\n" + body.itemId() + "\n" + body.quantity(),
            UUID.randomUUID(),
            id -> bookings.create(id, user.getName(), key, body.itemId(), body.quantity()));
    var result = toResponse(response);
    var status = HttpStatus.resolve(response.status());
    if (status != HttpStatus.CREATED && status != HttpStatus.ACCEPTED) {
      return result;
    }
    // A replay carries the id of the first request, not the one just drawn
    return ResponseEntity.status(status)
        .headers(result.getHeaders())
        .location(URI.create("/api/v1/bookings/" + bookings.idIn(response.body())))
        .body(result.getBody());
  }

  @GetMapping("/{id}")
  @Operation(summary = "Get one of your bookings; poll this for the payment outcome")
  @ApiResponse(responseCode = "200", description = "The booking; ETag is its version")
  @ApiResponse(
      responseCode = "206",
      description = "include=item was asked for but inventory could not answer: `missing` lists it")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<BookingView> get(
      Principal user,
      @PathVariable("id") UUID id,
      @RequestParam(name = "include", required = false) String include,
      @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
    var booking = bookings.get(id, user.getName());
    var view = BookingView.of(booking);
    var status = HttpStatus.OK;
    if ("item".equals(include)) {
      var item = bookings.itemOf(booking, authorization);
      view = view.withItem(item);
      if (item == null) {
        // The booking itself is complete; only the part that lives in inventory is missing
        status = HttpStatus.PARTIAL_CONTENT;
      }
    }
    var response = ResponseEntity.status(status).eTag("\"" + booking.getVersion() + "\"");
    if (booking.paymentStatus() == PaymentStatus.PROCESSING
        || booking.getStatus() == BookingStatus.QUEUED) {
      response.header(HttpHeaders.RETRY_AFTER, "2");
    }
    return response.body(view);
  }

  @GetMapping
  @Operation(summary = "List your bookings, newest first")
  BookingService.Page list(
      Principal user,
      @RequestParam(name = "cursor", required = false) String cursor,
      @RequestParam(name = "limit", defaultValue = "50") @Min(1) @Max(100) int limit) {
    return bookings.list(user.getName(), cursor, limit);
  }

  @PostMapping("/{id}/cancel")
  @Idempotent
  @Operation(summary = "Cancel a booking that is awaiting payment")
  @ApiResponse(
      responseCode = "200",
      description = "Cancelled",
      content = @Content(schema = @Schema(implementation = BookingView.class)))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE, PAYMENT_IN_PROGRESS, REQUEST_IN_PROGRESS",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "412",
      description = "PRECONDITION_FAILED: If-Match names another version",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<String> cancel(
      Principal user,
      @PathVariable("id") UUID id,
      @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
      @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
      HttpServletRequest request) {
    var version = versionOf(ifMatch);
    var response =
        idempotent.execute(
            request,
            user.getName(),
            key,
            "cancel\n" + id,
            id,
            bookingId -> bookings.cancel(bookingId, user.getName(), key, version));
    return toResponse(response);
  }

  private static Long versionOf(String ifMatch) {
    if (ifMatch == null || "*".equals(ifMatch)) {
      return null;
    }
    try {
      return Long.valueOf(ifMatch.replace("\"", ""));
    } catch (NumberFormatException e) {
      throw new BookingException(
          ErrorCode.PRECONDITION_FAILED, "If-Match does not name a version of the booking.", e);
    }
  }

  private static ResponseEntity<String> toResponse(StoredResponse stored) {
    var failed = stored.status() >= 400;
    var response =
        ResponseEntity.status(stored.status())
            .contentType(failed ? MediaType.APPLICATION_PROBLEM_JSON : MediaType.APPLICATION_JSON);
    if (stored.replayed()) {
      response.header("Idempotent-Replay", "true");
    }
    return response.body(stored.body());
  }
}
