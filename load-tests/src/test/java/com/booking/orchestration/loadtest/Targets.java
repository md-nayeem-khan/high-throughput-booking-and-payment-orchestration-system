package com.booking.orchestration.loadtest;

import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.feed;
import static io.gatling.javaapi.core.CoreDsl.pause;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import io.gatling.javaapi.core.Assertion;
import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.http.HttpProtocolBuilder;

import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.details;

/**
 * What the simulations share: the system under test, a user's journey and the pass criteria.
 *
 * <p>Settings (system properties): {@code baseUrl} (default http://localhost:8001, the booking
 * service; use the gateway's address and a real token with {@code -Dtoken=...} to include it),
 * {@code itemId} (default load-test-item: seed it with scripts/seed-load-test-data.sh), {@code
 * scale} (default 1: multiplies the number of users, so a laptop can run a tenth of a scenario)
 * and {@code token} (a fixed bearer token of a PARTNER, which books for each virtual user by its
 * userId; otherwise every virtual user signs its own token with the local dev key, see {@link
 * DevTokens}).
 */
final class Targets {

  /** The service level objective: the P99 of creating a booking. */
  static final int P99_MILLIS = 300;

  private Targets() {}

  static String baseUrl() {
    return System.getProperty("baseUrl", "http://localhost:8001");
  }

  static double scale() {
    return Double.parseDouble(System.getProperty("scale", "1"));
  }

  /** `users` scaled by the {@code scale} property, but at least 1. */
  static int users(int users) {
    return Math.max(1, (int) Math.round(users * scale()));
  }

  static HttpProtocolBuilder protocol() {
    return http.baseUrl(baseUrl()).acceptHeader("application/json").contentTypeHeader("application/json");
  }

  /**
   * The item a journey books: `itemId`, or with `-Ditems=N` one of `itemId-0` .. `itemId-(N-1)` at
   * random. One item makes every reservation wait for the same row lock: a flash sale, which
   * measures that row; many measure the platform.
   */
  static String itemId() {
    var base = System.getProperty("itemId", "load-test-item");
    var items = Integer.getInteger("items", 1);
    return items <= 1
        ? base
        : base + "-" + java.util.concurrent.ThreadLocalRandom.current().nextInt(items);
  }

  /**
   * A new user for every journey, so that the per-user hold limit does not decide the result. With
   * a fixed token, a partner books for each of them.
   */
  private static Iterator<Map<String, Object>> users() {
    var fixed = System.getProperty("token");
    var tokens = fixed == null ? new DevTokens() : null;
    return Stream.generate(
            (Supplier<Map<String, Object>>)
                () -> {
                  var user = "load-user-" + UUID.randomUUID();
                  var itemId = itemId();
                  return Map.<String, Object>of(
                      "token", fixed != null ? fixed : tokens.forUser(user),
                      "body",
                      fixed != null
                          ? "{\"itemId\":\"" + itemId + "\",\"quantity\":1,\"userId\":\"" + user + "\"}"
                          : "{\"itemId\":\"" + itemId + "\",\"quantity\":1}");
                })
        .iterator();
  }

  /**
   * Book, look at the booking, and cancel it (which releases the hold): the journey of a user who
   * changes their mind. Creating is what the objective is about, so it is a named request.
   */
  static ScenarioBuilder journey(String name) {
    return scenario(name)
        .feed(users())
        .exec(
            http("create booking")
                .post("/api/v1/bookings")
                .header("Authorization", "Bearer #{token}")
                .header("Idempotency-Key", session -> UUID.randomUUID().toString())
                .body(io.gatling.javaapi.core.CoreDsl.StringBody("#{body}"))
                .check(status().is(201))
                .check(io.gatling.javaapi.core.CoreDsl.jsonPath("$.bookingId").saveAs("bookingId")))
        .pause(Duration.ofMillis(200), Duration.ofSeconds(1))
        .exec(
            http("get booking")
                .get("/api/v1/bookings/#{bookingId}")
                .header("Authorization", "Bearer #{token}")
                .check(status().is(200)))
        .pause(Duration.ofMillis(200), Duration.ofSeconds(1))
        .exec(
            http("cancel booking")
                .post("/api/v1/bookings/#{bookingId}/cancel")
                .header("Authorization", "Bearer #{token}")
                .header("Idempotency-Key", session -> UUID.randomUUID().toString())
                .check(status().is(200)));
  }

  /** The pass criteria of every simulation: P99 under 300 ms, and almost no failures. */
  static Assertion[] criteria() {
    return new Assertion[] {
      details("create booking").responseTime().percentile(99).lt(P99_MILLIS),
      global().successfulRequests().percent().gt(99.0)
    };
  }
}
