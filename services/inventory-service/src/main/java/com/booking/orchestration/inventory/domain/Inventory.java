package com.booking.orchestration.inventory.domain;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.booking.orchestration.inventory.error.ErrorCode;
import com.booking.orchestration.inventory.error.InventoryException;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * An item and its counters. Only the capacity is changed through this entity, guarded by the
 * version; the counters belong to the statements of {@link InventoryReservationRepository}, which
 * also advance the version.
 */
@Entity
@Table(name = "inventory")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Inventory {

  @Id private String itemId;

  @Column(nullable = false, updatable = false)
  private String name;

  @Column(nullable = false)
  private int totalCapacity;

  @Column(nullable = false, updatable = false)
  private int reserved;

  @Column(nullable = false, updatable = false)
  private int sold;

  @Column(nullable = false, updatable = false)
  private long priceMinor;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(nullable = false, updatable = false, length = 3)
  private String currency;

  @Column(nullable = false, updatable = false)
  private Instant eventDate;

  @Version private Long version;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  public int available() {
    return totalCapacity - reserved - sold;
  }

  public void changeCapacity(int capacity, Instant now) {
    var taken = reserved + sold;
    if (capacity < taken) {
      throw new InventoryException(
          ErrorCode.INVALID_STATE,
          "The capacity cannot go below the " + taken + " units already held or sold.");
    }
    totalCapacity = capacity;
    updatedAt = now;
  }
}
