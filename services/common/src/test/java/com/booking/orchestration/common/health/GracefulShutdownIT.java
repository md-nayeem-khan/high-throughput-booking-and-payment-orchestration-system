package com.booking.orchestration.common.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

import com.booking.orchestration.common.CommonTestApplication;
import com.booking.orchestration.common.testapp.DemoController;

/**
 * A request that is running when the service is told to stop gets its answer. The service is
 * started here, as it is in production, because the test is about stopping it.
 */
class GracefulShutdownIT {

  @Test
  void finishesWhatIsInFlightBeforeStopping() throws Exception {
    var context =
        new SpringApplicationBuilder(CommonTestApplication.class)
            .run("--server.port=0", "--spring.main.banner-mode=off");
    var port = context.getEnvironment().getProperty("local.server.port");
    assertThat(context.getEnvironment().getProperty("server.shutdown")).isEqualTo("graceful");
    DemoController.SLOW_STARTED.set(0);
    var client = HttpClient.newHttpClient();
    var slow =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/demo/slow?millis=2500"))
            .timeout(Duration.ofSeconds(20))
            .build();
    var inFlight = client.sendAsync(slow, HttpResponse.BodyHandlers.ofString());
    // Only once the request is being served does stopping the service have to wait for it
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> DemoController.SLOW_STARTED.get() > 0);

    var stopping = CompletableFuture.runAsync(context::close);
    var response = inFlight.get();
    stopping.get();

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("done");
    assertThat(context.isActive()).isFalse();
  }
}
