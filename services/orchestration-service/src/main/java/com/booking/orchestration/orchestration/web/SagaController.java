package com.booking.orchestration.orchestration.web;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.booking.orchestration.orchestration.domain.SagaInstance;
import com.booking.orchestration.orchestration.domain.SagaStatus;
import com.booking.orchestration.orchestration.domain.SagaStep;
import com.booking.orchestration.orchestration.saga.SagaCoordinator;
import com.booking.orchestration.orchestration.saga.SagaRunner;
import com.booking.orchestration.orchestration.saga.StartSaga;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Internal API: the Booking Service starts a saga when a payment is initiated and the gateway does
 * not route it. Starting is idempotent per booking.
 */
@RestController
@RequestMapping("/api/v1/sagas")
@RequiredArgsConstructor
@Tag(
    name = "Sagas",
    description = "Internal: not routed by the gateway; admins use /api/v1/admin/sagas")
class SagaController {

  private final SagaCoordinator coordinator;
  private final SagaRunner runner;

  record StartRequest(
      @Schema(example = "0b6f6e5e-3c1a-4f0e-9d7a-6f2b1c8e4a90") @NotNull UUID bookingId,
      @Schema(example = "user-7d1e") @NotBlank @Size(max = 100) String userId,
      @Schema(example = "concert-2026-front-row") @NotBlank @Size(max = 100) String itemId,
      @Schema(example = "2") @Positive int quantity,
      @Schema(description = "Integer minor units", example = "25800") @Positive long amountMinor,
      @Schema(example = "USD") @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
      @Schema(example = "tok_visa_4242") @NotBlank @Size(max = 255) String paymentToken,
      @Schema(description = "For the confirmation; stored encrypted", example = "ada@example.com")
          @Size(max = 320)
          String email,
      @Schema(example = "+15555550100") @Size(max = 32) String phone) {}

  record StepView(
      String step,
      String status,
      int attempt,
      String error,
      Instant issuedAt,
      Instant completedAt) {

    static StepView of(SagaStep step) {
      return new StepView(
          step.getStepName(),
          step.getStatus().name(),
          step.getRetryCount(),
          step.getError(),
          step.getIssuedAt(),
          step.getCompletedAt());
    }
  }

  record SagaView(
      UUID sagaId,
      UUID bookingId,
      UUID paymentId,
      SagaStatus status,
      String failureReason,
      int stepAttempts,
      Instant nextActionAt,
      Instant createdAt,
      Instant completedAt,
      List<StepView> steps) {

    static SagaView of(SagaInstance saga, List<SagaStep> steps) {
      return new SagaView(
          saga.getId(),
          saga.getBookingId(),
          saga.getPaymentId(),
          saga.getStatus(),
          saga.getFailureReason(),
          saga.getStepAttempts(),
          saga.getNextActionAt(),
          saga.getCreatedAt(),
          saga.getCompletedAt(),
          steps.stream().map(StepView::of).toList());
    }
  }

  @PostMapping
  @Operation(summary = "Start the payment saga of a booking (idempotent per booking)")
  @ApiResponse(
      responseCode = "202",
      description = "Started; a repeat for the same booking returns the live saga")
  @ApiResponse(responseCode = "400", description = "The request is invalid")
  ResponseEntity<SagaView> start(@Valid @RequestBody StartRequest request) {
    var saga =
        coordinator.start(
            new StartSaga(
                request.bookingId(),
                request.userId(),
                request.itemId(),
                request.quantity(),
                request.amountMinor(),
                request.currency(),
                request.paymentToken(),
                request.email(),
                request.phone()));
    runner.run(saga.getId());
    return ResponseEntity.accepted()
        .location(URI.create("/api/v1/sagas/" + saga.getId()))
        .body(SagaView.of(saga, List.of()));
  }

  @GetMapping("/{id}")
  @Operation(summary = "Where a saga is, with the steps taken")
  @ApiResponse(responseCode = "200", description = "The saga and its steps")
  @ApiResponse(responseCode = "404", description = "No such saga")
  SagaView get(@PathVariable("id") UUID id) {
    var saga =
        coordinator
            .find(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such saga."));
    return SagaView.of(saga, coordinator.stepsOf(id));
  }

  @PostMapping("/{id}/compensate")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(summary = "Operator: undo a saga that waits in MANUAL_REVIEW")
  @ApiResponse(responseCode = "202", description = "Compensation started: the saga is COMPENSATING")
  @ApiResponse(responseCode = "404", description = "No such saga")
  @ApiResponse(responseCode = "409", description = "The saga is not in MANUAL_REVIEW")
  Map<String, String> compensate(@PathVariable("id") UUID id) {
    try {
      coordinator.compensate(id);
    } catch (IllegalStateException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
    }
    runner.run(id);
    return Map.of("status", SagaStatus.COMPENSATING.name());
  }
}
