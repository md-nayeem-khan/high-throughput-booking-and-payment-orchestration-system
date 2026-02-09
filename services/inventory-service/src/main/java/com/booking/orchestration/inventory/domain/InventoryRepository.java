package com.booking.orchestration.inventory.domain;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface InventoryRepository extends JpaRepository<Inventory, String> {

  /**
   * The items booked most in the last week, then most ever, the busiest first; items nobody has
   * booked yet come last. From the item_popularity view (V3), refreshed by ItemPopularity.
   */
  @Query(
      nativeQuery = true,
      value =
          """
          SELECT i.* FROM inventory i
          LEFT JOIN item_popularity p ON p.item_id = i.item_id
          ORDER BY coalesce(p.recent_bookings, 0) DESC, coalesce(p.bookings, 0) DESC, i.item_id
          LIMIT :limit
          """)
  List<Inventory> mostBooked(@Param("limit") int limit);
}
