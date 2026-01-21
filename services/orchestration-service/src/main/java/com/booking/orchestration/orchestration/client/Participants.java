package com.booking.orchestration.orchestration.client;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Supplier;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** What the three clients share: how to build a client, and what a failure means. */
final class Participants {

  private Participants() {}

  static RestClient restClient(RestClient.Builder builder, String baseUrl, Duration timeout) {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build());
    factory.setReadTimeout(timeout);
    return builder.baseUrl(baseUrl).requestFactory(factory).build();
  }

  /**
   * Runs a call. A 4xx other than 408 and 429 is a no ({@link ParticipantRejectedException});
   * everything else that goes wrong is a failure of the call ({@link
   * ParticipantUnavailableException}).
   */
  static <T> T call(String participant, Supplier<T> request) {
    try {
      return request.get();
    } catch (HttpClientErrorException e) {
      var status = e.getStatusCode().value();
      if (status == 408 || status == 429) {
        throw new ParticipantUnavailableException(participant + " is busy", e);
      }
      throw new ParticipantRejectedException(
          status, participant + " answered " + status + ": " + e.getStatusText(), e);
    } catch (RestClientException e) {
      throw new ParticipantUnavailableException(participant + " is unavailable", e);
    }
  }
}
