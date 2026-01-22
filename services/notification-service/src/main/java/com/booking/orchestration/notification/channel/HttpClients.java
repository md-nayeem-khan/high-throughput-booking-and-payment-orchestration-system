package com.booking.orchestration.notification.channel;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

final class HttpClients {

  private HttpClients() {}

  static RestClient.Builder build(RestClient.Builder builder, String baseUrl, Duration timeout) {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build());
    factory.setReadTimeout(timeout);
    return builder.baseUrl(baseUrl).requestFactory(factory);
  }
}
