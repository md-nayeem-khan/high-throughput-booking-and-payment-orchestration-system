package com.booking.orchestration.inventory.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.booking.orchestration.common.jobs.JobMonitor;

/**
 * Refreshes the item_popularity view the cache warm-up reads (V3__item_popularity.sql). The refresh
 * is concurrent, so readers are never blocked, and one pod at a time does it: the others find the
 * advisory lock taken and skip that run.
 */
@Component
public class ItemPopularity {

  static final String JOB = "item-popularity-refresh";

  /** Any number unique to this job among the advisory locks of inventory_db. */
  private static final long LOCK = 7_301_001L;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final JobMonitor jobs;

  ItemPopularity(JdbcTemplate jdbc, TransactionTemplate transactions, JobMonitor jobs) {
    this.jdbc = jdbc;
    this.transactions = transactions;
    this.jobs = jobs;
  }

  @Scheduled(
      fixedDelayString = "${inventory.popularity.refresh-interval:PT10M}",
      initialDelayString = "${inventory.popularity.refresh-interval:PT10M}")
  public void run() {
    jobs.runCounting(JOB, this::refresh);
  }

  /**
   * @return 1 if this pod refreshed the view, 0 if another one is doing it
   */
  public int refresh() {
    var refreshed =
        transactions.execute(
            status -> {
              if (!Boolean.TRUE.equals(
                  jdbc.queryForObject(
                      "SELECT pg_try_advisory_xact_lock(?)", Boolean.class, LOCK))) {
                return 0;
              }
              jdbc.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY item_popularity");
              return 1;
            });
    return refreshed == null ? 0 : refreshed;
  }
}
