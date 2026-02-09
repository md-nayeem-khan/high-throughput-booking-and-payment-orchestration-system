package com.booking.orchestration.payment.idempotency;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** The idempotency_keys table (ADR-009). Leases are timed by the database clock. */
@Repository
@RequiredArgsConstructor
public class IdempotencyStore {

  /** A stored key. The response is absent while the request is still in progress. */
  public record Entry(
      String requestHash, UUID resourceId, Integer responseStatus, String responseBody) {

    public boolean completed() {
      return responseStatus != null;
    }
  }

  private final JdbcTemplate jdbc;

  /** Claims an unused key; false if it is already there. */
  boolean insert(String userId, String key, String requestHash, UUID resourceId) {
    return jdbc.update(
            "INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, state,"
                + " resource_id, lease_expires_at)"
                + " VALUES (?, ?, ?, 'IN_PROGRESS', ?, now() + interval '60 seconds')"
                + " ON CONFLICT DO NOTHING",
            userId,
            key,
            requestHash,
            resourceId)
        == 1;
  }

  public Optional<Entry> find(String userId, String key) {
    return jdbc
        .query(
            "SELECT request_hash, resource_id, response_status, response_body"
                + " FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
            (row, i) ->
                new Entry(
                    row.getString("request_hash"),
                    row.getObject("resource_id", UUID.class),
                    row.getObject("response_status", Integer.class),
                    row.getString("response_body")),
            userId,
            key)
        .stream()
        .findFirst();
  }

  /** Takes over an unfinished request whose lease ran out. */
  boolean takeOver(String userId, String key) {
    return jdbc.update(
            "UPDATE idempotency_keys SET lease_expires_at = now() + interval '60 seconds'"
                + " WHERE user_id = ? AND idempotency_key = ? AND state = 'IN_PROGRESS'"
                + " AND lease_expires_at <= now()",
            userId,
            key)
        == 1;
  }

  /** Ends the lease early, so that a retry may run at once, with the same resource id. */
  public void releaseLease(String userId, String key) {
    jdbc.update(
        "UPDATE idempotency_keys SET lease_expires_at = now()"
            + " WHERE user_id = ? AND idempotency_key = ? AND state = 'IN_PROGRESS'",
        userId,
        key);
  }

  /** Stores the response. Call it in the transaction that makes the change. */
  public void complete(String userId, String key, int status, String body) {
    jdbc.update(
        "UPDATE idempotency_keys SET state = 'COMPLETED', response_status = ?,"
            + " response_body = ?::jsonb"
            + " WHERE user_id = ? AND idempotency_key = ? AND state = 'IN_PROGRESS'",
        status,
        body,
        userId,
        key);
  }

  /** Rows one purge statement deletes: short transactions, no long lock on the table. */
  static final int PURGE_BATCH = 5_000;

  /**
   * Keys are forgotten after 7 days, {@link #PURGE_BATCH} at a time: the oldest, read in order from
   * the index on created_at (the order makes the planner use it), deleted by their row address. One
   * statement for every expired key scanned the table and held its locks for over a minute.
   *
   * @return how many keys were removed
   */
  @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
  public int purge() {
    var removed = 0;
    int batch;
    do {
      batch =
          jdbc.update(
              "DELETE FROM idempotency_keys WHERE ctid = ANY (ARRAY(SELECT ctid FROM"
                  + " idempotency_keys WHERE created_at < now() - interval '7 days'"
                  + " ORDER BY created_at LIMIT "
                  + PURGE_BATCH
                  + "))");
      removed += batch;
    } while (batch == PURGE_BATCH);
    return removed;
  }
}
