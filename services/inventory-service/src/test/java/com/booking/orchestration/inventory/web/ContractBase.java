package com.booking.orchestration.inventory.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.booking.orchestration.inventory.error.ErrorCode;
import com.booking.orchestration.inventory.error.InventoryException;
import com.booking.orchestration.inventory.service.InventoryService;

import io.restassured.module.mockmvc.RestAssuredMockMvc;

/**
 * What the Inventory Service says in answer to each contract in src/test/resources/contracts. The
 * generated tests send the contract's request to the real controller (and its error handling) and
 * check the answer; the service behind it is a mock that does what the contract says.
 */
@WebMvcTest(InventoryController.class)
@AutoConfigureMockMvc(addFilters = false)
@TestPropertySource(
    properties = {
      "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost/jwks",
      "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://idp.local"
    })
public abstract class ContractBase {

  private static final UUID BOOKING = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000001");
  private static final UUID OTHER = UUID.fromString("6c2f8e0a-0000-4000-8000-000000000002");

  @Autowired private MockMvc mvc;
  @MockBean private InventoryService service;

  @BeforeEach
  void stub() {
    RestAssuredMockMvc.mockMvc(mvc);
    when(service.reserve(eq(BOOKING), eq("item-1"), eq(2)))
        .thenReturn(
            new InventoryService.Hold(12_900, "USD", Instant.parse("2026-01-29T12:10:00Z")));
    when(service.reserve(eq(OTHER), eq("sold-out"), eq(1)))
        .thenThrow(new InventoryException(ErrorCode.SOLD_OUT, "Requested 1 units; 0 available."));
    doThrow(new InventoryException(ErrorCode.INVALID_STATE, "The hold is gone."))
        .when(service)
        .confirm(eq(OTHER), any());
  }
}
