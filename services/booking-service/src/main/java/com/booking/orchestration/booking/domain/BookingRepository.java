package com.booking.orchestration.booking.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BookingRepository extends JpaRepository<Booking, UUID> {

  Optional<Booking> findByIdAndUserId(UUID id, String userId);

  /** A user's bookings, newest first. */
  List<Booking> findByUserIdOrderByCreatedAtDescIdDesc(String userId, Limit limit);

  /** The page after the booking created at `createdAt` with `id`. */
  @Query(
      value =
          "SELECT * FROM bookings WHERE user_id = :userId AND (created_at, id) < (:createdAt, :id)"
              + " ORDER BY created_at DESC, id DESC LIMIT :limit",
      nativeQuery = true)
  List<Booking> findPageAfter(
      @Param("userId") String userId,
      @Param("createdAt") Instant createdAt,
      @Param("id") UUID id,
      @Param("limit") int limit);

  /** Holds that still count towards the limits; one being paid for counts past its deadline. */
  @Query(
      "SELECT b.itemId FROM Booking b WHERE b.userId = :userId AND (b.status = QUEUED OR"
          + " (b.status = PENDING_PAYMENT AND (b.expiresAt > :now OR b.paymentInFlight = true)))")
  List<String> findHeldItemIds(@Param("userId") String userId, @Param("now") Instant now);

  long countByStatus(BookingStatus status);

  /** Bookings waiting for inventory, oldest first. */
  @Query("SELECT b.id FROM Booking b WHERE b.status = QUEUED ORDER BY b.createdAt")
  List<UUID> findQueuedIds(Limit limit);

  /** Overdue holds nothing is paying for. Those being paid for are the orchestrator's to expire. */
  @Query(
      "SELECT b.id FROM Booking b WHERE b.status = PENDING_PAYMENT AND b.expiresAt <= :now"
          + " AND b.paymentInFlight = false ORDER BY b.expiresAt")
  List<UUID> findExpiredIds(@Param("now") Instant now, Limit limit);
}
