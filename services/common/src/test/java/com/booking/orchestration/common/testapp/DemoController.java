package com.booking.orchestration.common.testapp;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.common.idempotency.Idempotent;

/** Endpoints that count how often they really ran. */
@RestController
public class DemoController {

  public record Order(String item, int quantity) {}

  public record Receipt(int number, String item) {}

  public static final AtomicInteger RUNS = new AtomicInteger();

  /** How many slow requests have begun, so that a test can wait until one is in flight. */
  public static final AtomicInteger SLOW_STARTED = new AtomicInteger();

  @Autowired RestClient.Builder clients;

  @Autowired Environment environment;

  /** What a request knows of its trace and its correlation id. */
  @GetMapping("/demo/where")
  public Map<String, String> where(
      @RequestHeader(name = "traceparent", required = false) String traceparent) {
    var seen = new HashMap<String, String>();
    seen.put("traceId", MDC.get("traceId"));
    seen.put("correlationId", MDC.get("correlationId"));
    seen.put("traceparent", traceparent);
    return seen;
  }

  /** Calls {@code /demo/where} over HTTP, as one service calls another. */
  @GetMapping("/demo/call")
  public Map<String, Map<String, String>> call() {
    var mine = where(null);
    Map<String, String> theirs =
        clients
            .build()
            .get()
            .uri("http://localhost:" + environment.getProperty("local.server.port") + "/demo/where")
            .retrieve()
            .body(new ParameterizedTypeReference<>() {});
    return Map.of("caller", mine, "callee", theirs);
  }

  /** A request that takes a while, to see what a shutdown does to it. */
  @GetMapping("/demo/slow")
  public String slow(@RequestParam long millis) throws InterruptedException {
    SLOW_STARTED.incrementAndGet();
    Thread.sleep(millis);
    return "done";
  }

  @PostMapping("/demo/entity")
  @Idempotent
  public ResponseEntity<Receipt> entity(@RequestBody Order order) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .header("Location", "/demo/" + order.item())
        .body(new Receipt(RUNS.incrementAndGet(), order.item()));
  }

  @PostMapping("/demo/text")
  @Idempotent
  public ResponseEntity<String> text(@RequestBody Order order) {
    return ResponseEntity.ok("{\"n\":" + RUNS.incrementAndGet() + "}");
  }

  @PostMapping("/demo/empty")
  @Idempotent
  public ResponseEntity<Void> empty() {
    RUNS.incrementAndGet();
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/demo/plain")
  @Idempotent
  public Receipt plain(@RequestBody Order order) {
    return new Receipt(RUNS.incrementAndGet(), order.item());
  }

  @PostMapping("/demo/fails")
  @Idempotent
  public ResponseEntity<String> fails() {
    if (RUNS.incrementAndGet() % 2 == 1) {
      throw new IllegalStateException("first attempt fails");
    }
    return ResponseEntity.ok("ok");
  }

  @PostMapping("/demo/rejected")
  @Idempotent
  public ResponseEntity<String> rejected() {
    RUNS.incrementAndGet();
    return ResponseEntity.status(HttpStatus.CONFLICT).body("sold out");
  }

  @PostMapping("/demo/accepted")
  @Idempotent
  public ResponseEntity<String> accepted() {
    RUNS.incrementAndGet();
    return ResponseEntity.accepted().body("working");
  }

  @PostMapping("/demo/custom")
  @Idempotent(header = "X-Request-Id")
  public ResponseEntity<String> custom() {
    return ResponseEntity.ok("n" + RUNS.incrementAndGet());
  }

  @PostMapping("/demo/null")
  @Idempotent
  public Receipt nothing() {
    RUNS.incrementAndGet();
    return null;
  }
}
