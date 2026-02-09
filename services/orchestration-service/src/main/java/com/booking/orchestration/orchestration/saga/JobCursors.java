package com.booking.orchestration.orchestration.saga;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.booking.orchestration.orchestration.client.PaymentClient.Position;

/**
 * The job_cursors table: where a job that walks through a list has got to. A cursor only moves
 * forward, so two pods running the job at once cannot move it back.
 */
@Repository
public class JobCursors {

  private final JdbcTemplate jdbc;

  JobCursors(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Where `job` has got to; empty if it has not started. */
  public Optional<Position> load(String job) {
    return jdbc
        .query(
            "SELECT position_at, position_id FROM job_cursors WHERE job = ?",
            (row, n) ->
                new Position(
                    row.getTimestamp("position_at").toInstant(),
                    row.getObject("position_id", UUID.class)),
            job)
        .stream()
        .findFirst();
  }

  /** Moves the cursor of `job` to `to`, unless it is already there or further. */
  public void advance(String job, Position to) {
    jdbc.update(
        "INSERT INTO job_cursors (job, position_at, position_id) VALUES (?, ?, ?)"
            + " ON CONFLICT (job) DO UPDATE SET position_at = EXCLUDED.position_at,"
            + " position_id = EXCLUDED.position_id, updated_at = now()"
            + " WHERE (job_cursors.position_at, job_cursors.position_id)"
            + " < (EXCLUDED.position_at, EXCLUDED.position_id)",
        job,
        Timestamp.from(to.updatedAt()),
        to.paymentId());
  }
}
