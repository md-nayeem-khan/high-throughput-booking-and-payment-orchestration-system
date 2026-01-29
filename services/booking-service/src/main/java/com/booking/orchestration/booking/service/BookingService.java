package com.booking.orchestration.booking.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.booking.config.BookingProperties;
import com.booking.orchestration.booking.domain.Booking;
import com.booking.orchestration.booking.domain.BookingHistory;
import com.booking.orchestration.booking.domain.BookingHistoryRepository;
import com.booking.orchestration.booking.domain.BookingRepository;
import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.booking.domain.StatusReason;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.error.ErrorCode;
import com.booking.orchestration.booking.idempotency.IdempotencyStore;
import com.booking.orchestration.booking.idempotency.StoredResponse;
import com.booking.orchestration.booking.inventory.InventoryClient;
import com.booking.orchestration.booking.inventory.InventoryClient.ReleaseReason;
import com.booking.orchestration.common.resilience.DatabaseRetry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The booking lifecycle. Transactions are explicit because no call to another service may run
 * inside one.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

  private static final int CREATED = 201;
  private static final int OK = 200;
  private static final int ACCEPTED = 202;

  /** A page of a user's history; `nextCursor` is null on the last one. */
  public record Page(List<BookingView> items, String nextCursor) {

    public Page {
      items = List.copyOf(items);
    }
  }

  private final BookingRepository bookings;
  private final BookingHistoryRepository history;
  private final InventoryClient inventory;
  private final IdempotencyStore idempotency;
  private final TransactionTemplate transactions;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final BookingProperties properties;
  private final Clock clock;
  private final BookingMetrics metrics;
  private final BookingEvents events;

  /** Holds inventory and records the booking, both under `bookingId`. */
  @DatabaseRetry
  public StoredResponse create(
      UUID bookingId, String userId, String key, String itemId, int quantity) {
    try {
      var response = place(bookingId, userId, key, itemId, quantity);
      if (!response.replayed()) {
        metrics.request(response.status() == ACCEPTED ? "queued" : "created");
      }
      return response;
    } catch (BookingException e) {
      metrics.request(BookingMetrics.outcomeOf(e.getCode()));
      throw e;
    }
  }

  private StoredResponse place(
      UUID bookingId, String userId, String key, String itemId, int quantity) {
    // A run of this request that already committed must not be judged against its own hold
    if (!bookings.existsById(bookingId)) {
      // Refuse early, before holding anything; checked again under a lock below
      requireWithinHoldLimit(userId, itemId);
    }
    InventoryClient.Hold hold;
    try {
      hold = inventory.reserve(bookingId, itemId, quantity);
    } catch (BookingException e) {
      if (e.getCode() == ErrorCode.SERVICE_UNAVAILABLE && properties.queue().enabled()) {
        // Inventory cannot be asked: take the booking now and hold the units when it can
        return enqueue(bookingId, userId, key, itemId, quantity);
      }
      throw e;
    }
    if (hold.unitPriceMinor() <= 0) {
      throw new BookingException(ErrorCode.SERVICE_UNAVAILABLE, "The item has no valid price.");
    }
    var amount = Math.multiplyExact(hold.unitPriceMinor(), quantity);
    try {
      return transactions.execute(
          tx -> {
            lockHoldsOf(userId);
            if (bookings.existsById(bookingId)) {
              // A slower run of this same request got here first
              var stored = idempotency.find(userId, key).orElseThrow();
              return new StoredResponse(stored.responseStatus(), stored.responseBody(), true);
            }
            requireWithinHoldLimit(userId, itemId);
            var booking =
                bookings.saveAndFlush(
                    Booking.hold(
                        bookingId,
                        userId,
                        itemId,
                        quantity,
                        amount,
                        hold.currency(),
                        hold.expiresAt(),
                        clock.instant()));
            history.save(BookingHistory.of(booking, null));
            events.created(booking);
            metrics.statusChange(booking.getStatus());
            var body = toJson(BookingView.of(booking));
            idempotency.complete(userId, key, CREATED, body);
            return new StoredResponse(CREATED, body, false);
          });
    } catch (BookingException e) {
      releaseQuietly(bookingId, itemId, ReleaseReason.COMPENSATION);
      throw e;
    }
  }

  /** Accepts a booking without a hold. The same booking id is used when the hold is made later. */
  private StoredResponse enqueue(
      UUID bookingId, String userId, String key, String itemId, int quantity) {
    log.warn("Inventory is unavailable; queueing booking {}", bookingId);
    return transactions.execute(
        tx -> {
          lockHoldsOf(userId);
          if (bookings.existsById(bookingId)) {
            var stored = idempotency.find(userId, key).orElseThrow();
            return new StoredResponse(stored.responseStatus(), stored.responseBody(), true);
          }
          requireWithinHoldLimit(userId, itemId);
          var booking =
              bookings.saveAndFlush(
                  Booking.queued(bookingId, userId, itemId, quantity, clock.instant()));
          history.save(BookingHistory.of(booking, null));
          events.created(booking);
          metrics.statusChange(booking.getStatus());
          var body = toJson(BookingView.of(booking));
          idempotency.complete(userId, key, ACCEPTED, body);
          return new StoredResponse(ACCEPTED, body, false);
        });
  }

  /**
   * Tries to hold the inventory of a queued booking. Returns whether it left the queue; false means
   * inventory is still unreachable.
   */
  public boolean promote(UUID bookingId) {
    var booking = bookings.findById(bookingId).orElse(null);
    if (booking == null || booking.getStatus() != BookingStatus.QUEUED) {
      return false;
    }
    if (booking.getCreatedAt().plus(properties.queue().maxWait()).isBefore(clock.instant())) {
      abandon(booking, StatusReason.QUEUE_TIMEOUT);
      metrics.queueSettled("timeout");
      return true;
    }
    InventoryClient.Hold hold;
    try {
      hold = inventory.reserve(bookingId, booking.getItemId(), booking.getQuantity());
    } catch (BookingException e) {
      if (e.getCode() == ErrorCode.SOLD_OUT || e.getCode() == ErrorCode.NOT_FOUND) {
        abandon(booking, StatusReason.SOLD_OUT);
        metrics.queueSettled("sold_out");
        return true;
      }
      metrics.queueSettled("unavailable");
      return false;
    }
    try {
      var amount = Math.multiplyExact(hold.unitPriceMinor(), booking.getQuantity());
      transition(bookingId, (b, now) -> b.price(amount, hold.currency(), hold.expiresAt(), now));
      metrics.queueSettled("promoted");
      return true;
    } catch (BookingException e) {
      // Cancelled while it was being held
      releaseQuietly(bookingId, booking.getItemId(), ReleaseReason.COMPENSATION);
      return false;
    }
  }

  private void abandon(Booking booking, StatusReason reason) {
    try {
      transition(booking.getId(), (b, now) -> b.abandon(reason, now));
    } catch (BookingException e) {
      return; // no longer queued
    }
    // An earlier reserve may have succeeded without our hearing of it
    releaseQuietly(booking.getId(), booking.getItemId(), ReleaseReason.EXPIRY);
  }

  /** Adds the item's live availability; null if inventory cannot say. */
  public BookingView.Item itemOf(Booking booking, String authorization) {
    try {
      var found = inventory.availability(booking.getItemId(), authorization);
      return new BookingView.Item(found.available(), found.stale());
    } catch (BookingException e) {
      return null;
    }
  }

  /** The booking id in a stored response. */
  public String idIn(String body) {
    try {
      return json.readTree(body).path("bookingId").asText();
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  public Booking get(UUID bookingId, String userId) {
    return bookings.findByIdAndUserId(bookingId, userId).orElseThrow(BookingService::noSuchBooking);
  }

  /** A booking by id alone: for the other services, which are not acting for a user. */
  public Booking find(UUID bookingId) {
    return bookings.findById(bookingId).orElseThrow(BookingService::noSuchBooking);
  }

  public Page list(String userId, String cursor, int limit) {
    // One extra row tells whether there is a next page
    List<Booking> rows;
    if (cursor == null) {
      rows = bookings.findByUserIdOrderByCreatedAtDescIdDesc(userId, Limit.of(limit + 1));
    } else {
      var after = BookingCursor.parse(cursor);
      rows = bookings.findPageAfter(userId, after.createdAt(), after.id(), limit + 1);
    }
    var more = rows.size() > limit;
    var page = more ? rows.subList(0, limit) : rows;
    return new Page(
        page.stream().map(BookingView::of).toList(),
        more ? BookingCursor.after(page.get(limit - 1)) : null);
  }

  /**
   * Cancels the user's own unpaid booking and releases its hold.
   *
   * @param expectedVersion if not null, cancel only that version
   */
  @DatabaseRetry
  public StoredResponse cancel(UUID bookingId, String userId, String key, Long expectedVersion) {
    record Cancelled(String itemId, String body) {}

    var cancelled =
        retryingConflicts(
            () ->
                transactions.execute(
                    tx -> {
                      var booking = get(bookingId, userId);
                      if (expectedVersion != null
                          && !expectedVersion.equals(booking.getVersion())) {
                        throw new BookingException(
                            ErrorCode.PRECONDITION_FAILED, "The booking is at another version.");
                      }
                      try {
                        apply(booking, Booking::cancel);
                      } catch (BookingException e) {
                        throw new BookingException(e, BookingView.of(booking));
                      }
                      var body = toJson(BookingView.of(booking));
                      idempotency.complete(userId, key, OK, body);
                      return new Cancelled(booking.getItemId(), body);
                    }));
    // Also when it was cancelled before: an earlier release may have failed
    releaseQuietly(bookingId, cancelled.itemId(), ReleaseReason.USER_CANCELLED);
    return new StoredResponse(OK, cancelled.body(), false);
  }

  /** Marks a booking as paid for. For the payment saga; there is no public endpoint. */
  public Booking confirm(UUID bookingId) {
    return transition(bookingId, Booking::confirm);
  }

  /** Marks a confirmed booking as fulfilled. There is no public endpoint. */
  public Booking complete(UUID bookingId) {
    return transition(bookingId, Booking::complete);
  }

  /** Expires an unpaid hold, then releases its inventory: booking first, so a paid one is safe. */
  public void expire(UUID bookingId, StatusReason reason) {
    var booking = transition(bookingId, (b, now) -> b.expire(reason, now));
    releaseQuietly(bookingId, booking.getItemId(), ReleaseReason.EXPIRY);
  }

  /**
   * Expires an unpaid booking for the expiration job: as a timeout if its hold ran out, otherwise
   * because it stayed unpaid for too long. The inventory is released after the booking ends.
   */
  public void expireUnpaid(UUID bookingId) {
    var booking =
        transition(
            bookingId,
            (b, now) ->
                b.expire(
                    b.holdHasRunOut(now) ? StatusReason.TIMEOUT : StatusReason.STALE_PENDING, now));
    releaseQuietly(bookingId, booking.getItemId(), ReleaseReason.EXPIRY);
  }

  private Booking transition(UUID bookingId, BiPredicate<Booking, Instant> change) {
    return retryingConflicts(
        () ->
            transactions.execute(
                tx -> {
                  var booking =
                      bookings.findById(bookingId).orElseThrow(BookingService::noSuchBooking);
                  apply(booking, change);
                  return booking;
                }));
  }

  private void apply(Booking booking, BiPredicate<Booking, Instant> change) {
    var from = booking.getStatus();
    if (change.test(booking, clock.instant())) {
      bookings.flush();
      history.save(BookingHistory.of(booking, from));
      events.changed(booking);
      metrics.statusChange(booking.getStatus());
    }
  }

  /** A lost race is run again, against what the winner left behind. */
  private static <T> T retryingConflicts(Supplier<T> action) {
    try {
      return action.get();
    } catch (OptimisticLockingFailureException e) {
      return action.get();
    }
  }

  private void requireWithinHoldLimit(String userId, String itemId) {
    var held = bookings.findHeldItemIds(userId, clock.instant());
    var limit = properties.holdLimit();
    if (held.size() >= limit.perUser()
        || held.stream().filter(itemId::equals).count() >= limit.perItem()) {
      throw new BookingException(
          ErrorCode.HOLD_LIMIT_EXCEEDED,
          "Pay for or cancel an existing hold before making another.");
    }
  }

  /** Makes one user's concurrent creations take turns, until the transaction ends. */
  private void lockHoldsOf(String userId) {
    jdbc.query(
        "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", row -> {}, "holds:" + userId);
  }

  /** The booking has already changed; inventory reclaims holds it never hears about. */
  private void releaseQuietly(UUID bookingId, String itemId, ReleaseReason reason) {
    try {
      inventory.release(bookingId, itemId, reason);
    } catch (BookingException e) {
      log.warn("Could not release the hold of booking {} ({})", bookingId, reason, e);
    }
  }

  private String toJson(BookingView view) {
    try {
      return json.writeValueAsString(view);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private static BookingException noSuchBooking() {
    return new BookingException(ErrorCode.NOT_FOUND, "There is no such booking.");
  }
}
