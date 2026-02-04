package com.booking.orchestration.booking.service;

import java.util.Set;

import com.booking.orchestration.booking.domain.Booking;

/**
 * Who calls, and in which roles: what they may see and do with bookings.
 *
 * <ul>
 *   <li>USER: their own bookings.
 *   <li>PARTNER: books for its customers, and sees and cancels the bookings it made.
 *   <li>SUPPORT: sees every booking, and refunds paid ones.
 *   <li>ADMIN: sees and cancels every booking, and refunds.
 * </ul>
 *
 * @param subject the token's subject: a user's id, or a partner's client id
 */
public record Caller(String subject, Set<Role> roles) {

  public enum Role {
    USER,
    ADMIN,
    PARTNER,
    SUPPORT
  }

  public Caller {
    roles = Set.copyOf(roles);
  }

  public static Caller of(String subject, Role... roles) {
    return new Caller(subject, Set.of(roles));
  }

  public boolean is(Role role) {
    return roles.contains(role);
  }

  /** Support and administrators see every booking. */
  public boolean isStaff() {
    return is(Role.ADMIN) || is(Role.SUPPORT);
  }

  /** Whether the booking is one the caller may see. */
  public boolean canSee(Booking booking) {
    return isStaff()
        || (is(Role.USER) && subject.equals(booking.getUserId()))
        || (is(Role.PARTNER) && subject.equals(booking.getCreatedBy()));
  }

  /** Whether the caller may cancel the booking: one they may see, unless they only support. */
  public boolean canCancel(Booking booking) {
    return is(Role.ADMIN)
        || (is(Role.USER) && subject.equals(booking.getUserId()))
        || (is(Role.PARTNER) && subject.equals(booking.getCreatedBy()));
  }
}
