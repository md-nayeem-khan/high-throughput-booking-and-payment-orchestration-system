package com.booking.orchestration.notification.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** One delivery attempt. */
@Entity
@Table(name = "notification_log")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class NotificationLog {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(nullable = false, updatable = false)
  private UUID notificationId;

  @JdbcTypeCode(SqlTypes.SMALLINT)
  @Column(nullable = false, updatable = false)
  private int attempt;

  /** SUCCESS or FAILED, as the table's CHECK constraint has it. */
  @Column(nullable = false, updatable = false)
  private String outcome;

  @Column(nullable = false, updatable = false)
  private String provider;

  @Column(updatable = false)
  private String providerMessageId;

  @Column(updatable = false, length = 1000)
  private String errorMessage;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  public static NotificationLog attempt(
      UUID notificationId,
      int attempt,
      String provider,
      String providerMessageId,
      String error,
      Instant now) {
    var log = new NotificationLog();
    log.notificationId = notificationId;
    log.attempt = attempt;
    log.outcome = error == null ? "SUCCESS" : "FAILED";
    log.provider = provider;
    log.providerMessageId = providerMessageId;
    log.errorMessage = error == null || error.length() <= 1000 ? error : error.substring(0, 1000);
    log.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    return log;
  }
}
