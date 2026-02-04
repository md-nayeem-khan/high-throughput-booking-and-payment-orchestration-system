package com.booking.orchestration.booking.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BookingRepository extends JpaRepository<Booking, UUID> {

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

  /** The bookings a partner made for its customers, newest first. */
  List<Booking> findByCreatedByOrderByCreatedAtDescIdDesc(String createdBy, Limit limit);

  /** The page of a partner's bookings after the one created at `createdAt` with `id`. */
  @Query(
      value =
          "SELECT * FROM bookings WHERE created_by = :createdBy"
              + " AND (created_at, id) < (:createdAt, :id)"
              + " ORDER BY created_at DESC, id DESC LIMIT :limit",
      nativeQuery = true)
  List<Booking> findPageCreatedByAfter(
      @Param("createdBy") String createdBy,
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

  /**
   * Holds nothing is paying for that are overdue, or were created before `staleBefore` and are
   * still unpaid. Those being paid for are the orchestrator's to expire.
   */
  @Query(
      "SELECT b.id FROM Booking b WHERE b.status = PENDING_PAYMENT AND b.paymentInFlight = false"
          + " AND (b.expiresAt <= :now OR b.createdAt <= :staleBefore) ORDER BY b.createdAt")
  List<UUID> findExpiredIds(
      @Param("now") Instant now, @Param("staleBefore") Instant staleBefore, Limit limit);
}
