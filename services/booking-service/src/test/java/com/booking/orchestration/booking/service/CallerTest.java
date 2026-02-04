package com.booking.orchestration.booking.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.service.Caller.Role;

class CallerTest {

  private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

  private final Booking own = booking("alice", null);
  private final Booking madeByPartner = booking("bob", "partner-1");

  @Test
  void usersSeeAndCancelOnlyTheirOwn() {
    var alice = Caller.of("alice", Role.USER);

    assertThat(alice.canSee(own)).isTrue();
    assertThat(alice.canCancel(own)).isTrue();
    assertThat(alice.canSee(madeByPartner)).isFalse();
    assertThat(alice.canCancel(madeByPartner)).isFalse();
    assertThat(alice.isStaff()).isFalse();
  }

  @Test
  void partnersSeeAndCancelWhatTheyMade() {
    var partner = Caller.of("partner-1", Role.PARTNER);

    assertThat(partner.canSee(madeByPartner)).isTrue();
    assertThat(partner.canCancel(madeByPartner)).isTrue();
    assertThat(partner.canSee(own)).isFalse();
    assertThat(Caller.of("partner-2", Role.PARTNER).canSee(madeByPartner)).isFalse();
    // A partner's id is not a user id: it does not own bookings made for a user of that name
    assertThat(partner.canSee(booking("partner-1", null))).isFalse();
  }

  @Test
  void supportSeesEverythingButCancelsNothing() {
    var support = Caller.of("s", Role.SUPPORT);

    assertThat(support.isStaff()).isTrue();
    assertThat(support.canSee(own)).isTrue();
    assertThat(support.canSee(madeByPartner)).isTrue();
    assertThat(support.canCancel(own)).isFalse();
  }

  @Test
  void adminsSeeAndCancelEverything() {
    var admin = Caller.of("a", Role.ADMIN);

    assertThat(admin.isStaff()).isTrue();
    assertThat(admin.canSee(madeByPartner)).isTrue();
    assertThat(admin.canCancel(madeByPartner)).isTrue();
  }

  @Test
  void aCallerWithoutRolesMayDoNothing() {
    var nobody = Caller.of("alice");

    assertThat(nobody.canSee(own)).isFalse();
    assertThat(nobody.canCancel(own)).isFalse();
  }

  private static Booking booking(String userId, String partner) {
    return Booking.hold(
            UUID.randomUUID(), userId, "item-1", 1, 100, "USD", NOW.plusSeconds(60), NOW)
        .bookedBy(partner);
  }
}
