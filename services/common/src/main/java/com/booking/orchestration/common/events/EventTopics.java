package com.booking.orchestration.common.events;

/** The topics of the platform's events, and the dead-letter topic of each. */
public final class EventTopics {

  public static final String BOOKING = "booking-events";
  public static final String PAYMENT = "payment-events";
  public static final String INVENTORY = "inventory-events";

  /** Saga to Notification Service: carries contact details, so it is kept apart from the rest. */
  public static final String NOTIFICATION = "notification-requests";

  private EventTopics() {}

  /** Where a record that could not be processed goes. */
  public static String deadLetterOf(String topic) {
    return topic + ".DLT";
  }
}
