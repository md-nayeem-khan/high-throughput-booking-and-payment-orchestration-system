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
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/v1/admin/inventory/{itemId}")
@Tag(name = "Inventory administration")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ADMIN')")
class AdminInventoryController {

  /** An Integer, so that a missing capacity is refused instead of read as 0. */
  record CapacityRequest(@NotNull @PositiveOrZero Integer totalCapacity) {}

  record Counters(String itemId, int totalCapacity, int reserved, int sold, int available) {}

  private final InventoryService service;

  @PutMapping("/capacity")
  @Operation(summary = "Set an item's capacity (role ADMIN)")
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
