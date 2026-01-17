package com.booking.orchestration.booking.domain;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface BookingHistoryRepository extends JpaRepository<BookingHistory, Long> {

  List<BookingHistory> findByBookingIdOrderByBookingVersion(UUID bookingId);
}
