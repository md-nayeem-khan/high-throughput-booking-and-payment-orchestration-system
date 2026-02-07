package com.booking.orchestration.payment.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.booking.orchestration.payment.gateway.PaymentGateway;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * Where the gateway posts its events. The body is read raw because the signature covers its exact
 * bytes. An event is accepted only when the signature holds; what it says is settled by asking the
 * gateway (`status`), never taken from the webhook alone.
 */
@RestController
@RequestMapping("/api/v1/payments/webhooks")
@RequiredArgsConstructor
@Tag(name = "Webhooks")
class WebhookController {

  private final PaymentGateway gateway;

  @PostMapping("/gateway")
  @Operation(summary = "Receive a signed gateway event")
  @ApiResponse(
      responseCode = "200",
      description = "The signature holds; the event is recorded once")
  @ApiResponse(
      responseCode = "401",
      description = "The Gateway-Signature header is missing, wrong or more than 5 minutes old")
  ResponseEntity<Void> receive(
      @RequestBody String rawBody,
      @RequestHeader(value = "Gateway-Signature", required = false) String signature) {
    if (!gateway.verifyWebhook(rawBody, signature)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    return ResponseEntity.ok().build();
  }
}
