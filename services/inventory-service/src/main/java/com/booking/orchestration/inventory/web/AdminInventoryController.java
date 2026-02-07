package com.booking.orchestration.inventory.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.inventory.service.InventoryService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/admin/inventory/{itemId}")
@Tag(name = "Inventory administration")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
class AdminInventoryController {

  private static final String PROBLEM = "application/problem+json";

  /** An Integer, so that a missing capacity is refused instead of read as 0. */
  record CapacityRequest(@Schema(example = "500") @NotNull @PositiveOrZero Integer totalCapacity) {}

  record Counters(String itemId, int totalCapacity, int reserved, int sold, int available) {}

  private final InventoryService service;

  @PutMapping("/capacity")
  @Operation(summary = "Set an item's capacity (role ADMIN)")
  @ApiResponse(responseCode = "200", description = "The item's counters after the change")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "403",
      description = "FORBIDDEN: not an ADMIN",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "409",
      description = "INVALID_STATE: below the units already held or sold",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description =
          "SERVICE_UNAVAILABLE: the item kept changing; retried with backoff, then given up",
      content = @Content(mediaType = PROBLEM))
  Counters changeCapacity(
      @PathVariable String itemId, @Valid @RequestBody CapacityRequest request) {
    var item = service.changeCapacity(itemId, request.totalCapacity());
    return new Counters(
        item.getItemId(),
        item.getTotalCapacity(),
        item.getReserved(),
        item.getSold(),
        item.available());
  }
}
