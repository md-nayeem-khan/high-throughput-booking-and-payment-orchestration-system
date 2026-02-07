package com.booking.orchestration.inventory.web;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.inventory.service.InventoryService;
import com.booking.orchestration.inventory.service.ReleaseReason;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/inventory/{itemId}")
@Tag(name = "Inventory")
@RequiredArgsConstructor
class InventoryController {

  private static final String PROBLEM = "application/problem+json";

  private static final String BOOKING_ID = "0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90";

  /** Integer minor units: 12900 USD is 129.00 USD. */
  record Money(
      @Schema(example = "12900") long amountMinor, @Schema(example = "USD") String currency) {}

  record Availability(
      @Schema(example = "concert-2026-front-row") String itemId,
      @Schema(description = "Advisory: only a hold is a guarantee", example = "412") int available,
      Money price,
      @Schema(example = "2026-09-12T19:30:00Z") Instant eventDate) {}

  record ReserveRequest(
      @Schema(example = BOOKING_ID) @NotNull UUID bookingId,
      @Schema(example = "2") @Positive int quantity) {}

  record ReserveResponse(
      Money unitPrice, @Schema(example = "2026-08-03T12:10:00Z") Instant expiresAt) {}

  record ConfirmRequest(@Schema(example = BOOKING_ID) @NotNull UUID bookingId) {}

  record ReleaseRequest(
      @Schema(example = BOOKING_ID) @NotNull UUID bookingId, @NotNull ReleaseReason reason) {}

  private final InventoryService service;

  @GetMapping
  @Operation(summary = "Show an item's availability (advisory: only a hold is a guarantee)")
  @ApiResponse(
      responseCode = "200",
      description =
          "The availability. When the database is down, the last known one, with X-Cache: stale"
              + " and Warning: 110",
      headers = {
        @Header(name = "X-Cache", description = "`stale` when the answer is the last known one"),
        @Header(name = "Warning", description = "`110 - \"Response is Stale\"` with it")
      })
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: no such item",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE: the database is down and the item was never read before",
      content = @Content(mediaType = PROBLEM))
  ResponseEntity<Availability> get(@PathVariable String itemId) {
    var found = service.availability(itemId);
    var item = found.value();
    var response = ResponseEntity.ok();
    if (found.stale()) {
      // RFC 9111: the answer is the last known one, because the source could not be asked
      response
          .header(HttpHeaders.WARNING, "110 - \"Response is Stale\"")
          .header("X-Cache", "stale");
    }
    return response.body(
        new Availability(
            item.itemId(),
            item.available(),
            new Money(item.priceMinor(), item.currency()),
            item.eventDate()));
  }

  @PostMapping("/reserve")
  @SecurityRequirements
  @Operation(summary = "Internal: hold units for a booking")
  @ApiResponse(responseCode = "200", description = "Held, or the existing hold of this booking")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: no such item",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "SOLD_OUT, INVALID_STATE: the hold of this booking was released or differs",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE",
      content = @Content(mediaType = PROBLEM))
  ReserveResponse reserve(@PathVariable String itemId, @Valid @RequestBody ReserveRequest request) {
    var hold = service.reserve(request.bookingId(), itemId, request.quantity());
    return new ReserveResponse(new Money(hold.unitPriceMinor(), hold.currency()), hold.expiresAt());
  }

  @PostMapping("/confirm")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @SecurityRequirements
  @Operation(summary = "Internal: sell the units a booking holds")
  @ApiResponse(responseCode = "204", description = "Sold, also when already sold")
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: no hold for this booking",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE: the hold was released or expired",
      content = @Content(mediaType = PROBLEM))
  void confirm(@PathVariable String itemId, @Valid @RequestBody ConfirmRequest request) {
    service.confirm(request.bookingId(), itemId);
  }

  @PostMapping("/release")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @SecurityRequirements
  @Operation(summary = "Internal: free the units a booking holds")
  @ApiResponse(
      responseCode = "204",
      description = "Released, also when there was nothing left to release")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE: the units are already sold",
      content = @Content(mediaType = PROBLEM))
  void release(@PathVariable String itemId, @Valid @RequestBody ReleaseRequest request) {
    service.release(request.bookingId(), itemId, request.reason());
  }
}
