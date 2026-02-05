package com.booking.orchestration.notification.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** One message to one recipient on one channel, caused by one event. */
@Entity
@Table(name = "notifications")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Notification {

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID eventId;

  @Column(nullable = false, updatable = false)
  private String userId;

  @Column(nullable = false, updatable = false)
  private UUID bookingId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false)
  private NotificationType type;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false)
  private Channel channel;

  /** Encrypted in the database: personal data. */
  @Convert(converter = EncryptedRecipient.class)
  @Column(nullable = false, updatable = false)
  private String recipient;

  /** The values the template is filled with. */
  @Getter(AccessLevel.NONE)
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false, updatable = false)
  private Map<String, Object> payload;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private NotificationStatus status;

  @Version private Long version;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  private Instant sentAt;

  public static Notification pending(
      UUID eventId,
      String userId,
      UUID bookingId,
      NotificationType type,
      Channel channel,
      String recipient,
      Map<String, Object> payload,
      Instant now) {
    var notification = new Notification();
    notification.id = UUID.randomUUID();
    notification.eventId = eventId;
    notification.userId = userId;
    notification.bookingId = bookingId;
    notification.type = type;
    notification.channel = channel;
    notification.recipient = recipient;
    notification.payload = Map.copyOf(payload);
    notification.status = NotificationStatus.PENDING;
    notification.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    notification.updatedAt = notification.createdAt;
    return notification;
  }

  public Map<String, Object> getPayload() {
    return Map.copyOf(payload);
  }

  public boolean sent(Instant now) {
    if (status != NotificationStatus.PENDING) {
      return false;
    }
    status = NotificationStatus.SENT;
    sentAt = now.truncatedTo(ChronoUnit.MICROS);
    updatedAt = sentAt;
    return true;
  }

  public boolean failed(Instant now) {
    if (status != NotificationStatus.PENDING) {
      return false;
    }
    status = NotificationStatus.FAILED;
    updatedAt = now.truncatedTo(ChronoUnit.MICROS);
    return true;
  }
}
