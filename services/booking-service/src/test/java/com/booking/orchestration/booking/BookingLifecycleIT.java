package com.booking.orchestration.booking;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.booking.domain.BookingHistoryRepository;
import com.booking.orchestration.booking.domain.BookingRepository;
import com.booking.orchestration.booking.domain.BookingStatus;
import com.booking.orchestration.booking.domain.StatusReason;
import com.booking.orchestration.booking.error.BookingException;
import com.booking.orchestration.booking.idempotency.IdempotencyStore;
import com.booking.orchestration.booking.service.BookingService;
import com.booking.orchestration.booking.service.ExpirySweep;

class BookingLifecycleIT extends IntegrationTestBase {

  @Autowired private BookingService service;
  @Autowired private ExpirySweep sweep;
  @Autowired private IdempotencyStore idempotency;
  @Autowired private BookingRepository bookings;
  @Autowired private BookingHistoryRepository history;
  @Autowired private TransactionTemplate transactions;

  @Test
  void confirmsAndCompletesWithAHistoryOfEachStep() throws Exception {
    var id = book("item-1");

    service.confirm(id);
    service.confirm(id);
    var completed = service.complete(id);

    assertThat(completed.getStatus()).isEqualTo(BookingStatus.COMPLETED);
    assertThat(completed.getVersion()).isEqualTo(2);
    assertThat(history.findByBookingIdOrderByBookingVersion(id))
        .extracting(entry -> entry.getFromStatus() + ">" + entry.getToStatus())
        .containsExactly(
            "null>PENDING_PAYMENT", "PENDING_PAYMENT>CONFIRMED", "CONFIRMED>COMPLETED");
    assertThatThrownBy(() -> service.confirm(id)).isInstanceOf(BookingException.class);
    assertThatThrownBy(() -> service.confirm(UUID.randomUUID()))
        .isInstanceOf(BookingException.class);
  }

  @Test
  void rejectsAWriteBasedOnAnOldVersion() throws Exception {
    var id = book("item-1");
    var stale = bookings.findById(id).orElseThrow();
    service.confirm(id);
    stale.cancel(Instant.now());

    assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> bookings.save(stale)))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(bookings.findById(id).orElseThrow().getStatus()).isEqualTo(BookingStatus.CONFIRMED);
  }

  @Test
  void expiresOverdueHoldsButNotOnesBeingPaidFor() throws Exception {
    stubReserve(Instant.now().minusSeconds(1));
    var overdue = book("item-1");
    var beingPaid = book("item-2");
    jdbc.update("UPDATE bookings SET payment_in_flight = true WHERE id = ?", beingPaid);
    stubReserve(Instant.now().plusSeconds(600));
    var fresh = book("item-3");

    sweep.run();

    var expired = bookings.findById(overdue).orElseThrow();
    assertThat(expired.getStatus()).isEqualTo(BookingStatus.EXPIRED);
    assertThat(expired.getStatusReason()).isEqualTo(StatusReason.TIMEOUT);
    assertThat(statusOf(beingPaid)).isEqualTo(BookingStatus.PENDING_PAYMENT);
    assertThat(statusOf(fresh)).isEqualTo(BookingStatus.PENDING_PAYMENT);
    INVENTORY.verify(1, postRequestedFor(urlPathMatching(".*/release")));
  }

  @Test
  void clearsABacklogLargerThanOneBatchInOneRun() {
    jdbc.update(
        "INSERT INTO bookings (user_id, inventory_item_id, quantity, status, amount_minor,"
            + " expires_at) SELECT ?, 'item-' || n, 1, 'PENDING_PAYMENT', 100,"
            + " now() - interval '1 minute' FROM generate_series(1, 250) AS n",
        user);

    sweep.run();

    var pending =
        jdbc.queryForObject(
            "SELECT count(*) FROM bookings WHERE user_id = ? AND status = 'PENDING_PAYMENT'",
            Integer.class,
            user);
    assertThat(pending).isZero();
  }

  @Test
  void expiresAnUnpaidBookingOlderThanFiveMinutesEvenBeforeItsHoldRunsOut() throws Exception {
    stubReserve(Instant.now().plusSeconds(600));
    var old = book("item-1");
    var fresh = book("item-2");
    jdbc.update("UPDATE bookings SET created_at = now() - interval '6 minutes' WHERE id = ?", old);

    sweep.run();
    sweep.run(); // the job is idempotent: the second run has nothing to do

    assertThat(statusOf(old)).isEqualTo(BookingStatus.EXPIRED);
    assertThat(statusOf(fresh)).isEqualTo(BookingStatus.PENDING_PAYMENT);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type LIKE '%BookingCancelled'",
                Integer.class, old.toString()))
        .isEqualTo(1);
  }

  @Test
  void forgetsKeysAfterSevenDays() throws Exception {
    create("old", "item-1", 1);
    create("new", "item-2", 1);
    jdbc.update(
        "UPDATE idempotency_keys SET created_at = now() - interval '8 days'"
            + " WHERE user_id = ? AND idempotency_key = 'old'",
        user);

    idempotency.purge();

    assertThat(idempotency.find(user, "old")).isEmpty();
    assertThat(idempotency.find(user, "new")).isPresent();
  }

  private BookingStatus statusOf(UUID id) {
    return bookings.findById(id).orElseThrow().getStatus();
  }
}
