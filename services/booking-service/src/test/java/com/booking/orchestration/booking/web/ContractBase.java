package com.booking.orchestration.booking.web;

import static org.mockito.ArgumentMatchers.eq;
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

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.service.BookingService;

import io.restassured.module.mockmvc.RestAssuredMockMvc;

/**
 * What the Booking Service says in answer to each contract in src/test/resources/contracts: the
 * generated tests send the contract's request to the real controller and check the answer.
 */
@WebMvcTest(InternalBookingController.class)
@AutoConfigureMockMvc(addFilters = false)
@TestPropertySource(
    properties = {
      "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost/jwks",
      "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://idp.local"
    })
public abstract class ContractBase {

  private static final UUID KNOWN = UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b1");
  private static final UUID UNKNOWN = UUID.fromString("6c2f8e0a-0000-4000-8000-0000000000b2");
  private static final Instant NOW = Instant.parse("2026-01-29T12:00:00Z");

  @Autowired private MockMvc mvc;
  @MockBean private BookingService bookings;

  private static Booking pending() {
    return Booking.hold(KNOWN, "u1", "item-1", 2, 25_800, "USD", NOW.plusSeconds(600), NOW);
  }

  @BeforeEach
  void stub() {
    RestAssuredMockMvc.mockMvc(mvc);
    when(bookings.find(eq(KNOWN))).thenReturn(pending());
    when(bookings.find(eq(UNKNOWN)))
        .thenThrow(new BookingException(ErrorCode.NOT_FOUND, "There is no such booking."));
    var confirmed = pending();
    confirmed.confirm(NOW);
    when(bookings.confirm(eq(KNOWN))).thenReturn(confirmed);
  }
}
