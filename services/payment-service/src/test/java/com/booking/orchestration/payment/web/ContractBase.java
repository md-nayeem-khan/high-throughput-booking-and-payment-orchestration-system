package com.booking.orchestration.payment.web;

import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import com.booking.orchestration.payment.domain.Payment;
import com.booking.orchestration.payment.service.PaymentService;

import io.restassured.module.mockmvc.RestAssuredMockMvc;

/**
 * What the Payment Service says in answer to each contract in src/test/resources/contracts: the
 * generated tests send the contract's request to the real controller and check the answer.
 */
@WebMvcTest(InternalPaymentController.class)
@AutoConfigureMockMvc(addFilters = false)
public abstract class ContractBase {

  @Autowired private MockMvc mvc;
  @MockBean private PaymentService payments;

  @BeforeEach
  void stub() {
    RestAssuredMockMvc.mockMvc(mvc);
    var captured =
        Payment.authorizing(
            UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000c1"),
            UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b1"),
            "u1",
            25_800,
            "USD",
            Instant.parse("2026-01-29T12:00:00Z"));
    when(payments.capturedBefore(Duration.ofMinutes(2), PaymentService.CapturedCursor.START, 100))
        .thenReturn(List.of(captured));
    when(payments.capturedBefore(
            Duration.ofMinutes(2),
            new PaymentService.CapturedCursor(
                Instant.parse("2026-01-29T12:00:00Z"),
                UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000c1")),
            100))
        .thenReturn(List.of());
  }
}
