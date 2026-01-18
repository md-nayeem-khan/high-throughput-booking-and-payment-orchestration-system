package com.booking.orchestration.inventory.web;

import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import org.springframework.http.HttpStatus;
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
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/inventory/{itemId}")
@Tag(name = "Inventory")
@RequiredArgsConstructor
class InventoryController {

  record Money(long amountMinor, String currency) {}

  record Availability(String itemId, int available, Money price, Instant eventDate) {}

  record ReserveRequest(@NotNull UUID bookingId, @Positive int quantity) {}

  record ReserveResponse(Money unitPrice, Instant expiresAt) {}

  record ConfirmRequest(@NotNull UUID bookingId) {}

  record ReleaseRequest(@NotNull UUID bookingId, @NotNull ReleaseReason reason) {}

  private final InventoryService service;

  @GetMapping
  @Operation(summary = "Show an item's availability (advisory: only a hold is a guarantee)")
  Availability get(@PathVariable String itemId) {
    var item = service.get(itemId);
    return new Availability(
        item.getItemId(),
        item.available(),
        new Money(item.getPriceMinor(), item.getCurrency()),
        item.getEventDate());
  }

  @PostMapping("/reserve")
  @SecurityRequirements
  @Operation(summary = "Internal: hold units for a booking")
  ReserveResponse reserve(@PathVariable String itemId, @Valid @RequestBody ReserveRequest request) {
    var hold = service.reserve(request.bookingId(), itemId, request.quantity());
    return new ReserveResponse(new Money(hold.unitPriceMinor(), hold.currency()), hold.expiresAt());
  }

  @PostMapping("/confirm")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @SecurityRequirements
  @Operation(summary = "Internal: sell the units a booking holds")
  void confirm(@PathVariable String itemId, @Valid @RequestBody ConfirmRequest request) {
    service.confirm(request.bookingId(), itemId);
  }

  @PostMapping("/release")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @SecurityRequirements
  @Operation(summary = "Internal: free the units a booking holds")
  void release(@PathVariable String itemId, @Valid @RequestBody ReleaseRequest request) {
    service.release(request.bookingId(), itemId, request.reason());
  }
}
