package com.booking.orchestration.booking.inventory;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * For running locally without the inventory service: every item costs the same and is always
 * available, except `sold-out`.
 */
@Slf4j
@Component
@Profile("stub-inventory")
@RequiredArgsConstructor
class StubInventoryClient implements InventoryClient {

  private static final long UNIT_PRICE_MINOR = 10_000;
  private static final Duration HOLD_TTL = Duration.ofMinutes(10);

  private final Clock clock;

  @Override
  public Hold reserve(UUID bookingId, String itemId, int quantity) {
    if ("sold-out".equals(itemId)) {
      throw new BookingException(ErrorCode.SOLD_OUT, "Not enough units of the item are available.");
    }
    return new Hold(UNIT_PRICE_MINOR, "USD", clock.instant().plus(HOLD_TTL));
  }

  @Override
  public Availability availability(String itemId, String authorization) {
    return new Availability("sold-out".equals(itemId) ? 0 : 100, false);
  }

  @Override
  public void release(UUID bookingId, String itemId, ReleaseReason reason) {
    log.info("Released the stub hold of booking {} ({})", bookingId, reason);
  }
}
