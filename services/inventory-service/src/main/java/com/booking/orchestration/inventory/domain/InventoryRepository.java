package com.booking.orchestration.inventory.domain;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface InventoryRepository extends JpaRepository<Inventory, String> {

  /** The items with the most reservations ever made, the busiest first. */
  @Query(
      nativeQuery = true,
      value =
          """
          SELECT i.* FROM inventory i
          LEFT JOIN (SELECT item_id, count(*) AS bookings FROM inventory_reservations GROUP BY item_id) r
            ON r.item_id = i.item_id
          ORDER BY coalesce(r.bookings, 0) DESC, i.item_id
          LIMIT :limit
          """)
  List<Inventory> mostBooked(@Param("limit") int limit);
}
