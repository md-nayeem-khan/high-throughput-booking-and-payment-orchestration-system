package com.booking.orchestration.common.jobs;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the scheduled jobs under watch. Every run is counted by outcome and timed, the items a run
 * handled and the ones that failed are counted, and the time of the last success is a gauge, so
 * that a job that stopped (or only ever fails) can be alerted on: see {@code
 * ScheduledJobNotRunning} in observability/prometheus/alerts.yml.
 *
 * <p>A job passed here must be idempotent: running it twice, or on two pods at once, does no harm.
 */
@Slf4j
public class JobMonitor {

  /** What a run did: how many items it dealt with, and for how many that failed. */
  public record Result(int handled, int failed) {

    public static final Result NOTHING = new Result(0, 0);
  }

  /** The work of a job; it returns what it did. */
  @FunctionalInterface
  public interface Work {
    Result run();
  }

  private final MeterRegistry meters;
  private final Clock clock;
  private final Map<String, AtomicLong> lastSuccess = new ConcurrentHashMap<>();

  public JobMonitor(MeterRegistry meters, Clock clock) {
    this.meters = meters;
    this.clock = clock;
  }

  /**
   * Runs `work` once. A run that throws is a failed run, not an exception for the scheduler: the
   * next run is the retry.
   *
   * @return what the run did; {@link Result#NOTHING} if it failed
   */
  public Result run(String job, Work work) {
    var timer = Timer.start(meters);
    try {
      var result = work.run();
      meters.counter("job.items", "job", job, "result", "handled").increment(result.handled());
      meters.counter("job.items", "job", job, "result", "failed").increment(result.failed());
      var outcome = result.failed() == 0 ? "success" : "partial";
      meters.counter("job.runs", "job", job, "outcome", outcome).increment();
      if (result.failed() == 0) {
        lastSuccess(job).set(clock.instant().getEpochSecond());
      }
      if (result.handled() > 0 || result.failed() > 0) {
        log.info("Job {} handled {} item(s), {} failed", job, result.handled(), result.failed());
      }
      return result;
    } catch (RuntimeException e) {
      meters.counter("job.runs", "job", job, "outcome", "failure").increment();
      log.error("Job {} failed; the next run tries again", job, e);
      return Result.NOTHING;
    } finally {
      timer.stop(meters.timer("job.duration", "job", job));
    }
  }

  /** For a job that counts what it did as a number. */
  public int runCounting(String job, IntSupplier work) {
    return run(job, () -> new Result(work.getAsInt(), 0)).handled();
  }

  private AtomicLong lastSuccess(String job) {
    return lastSuccess.computeIfAbsent(
        job,
        name -> {
          var seconds = new AtomicLong();
          meters.gauge(
              "job.last.success.timestamp.seconds",
              java.util.List.of(io.micrometer.core.instrument.Tag.of("job", name)),
              seconds);
          return seconds;
        });
  }
}
