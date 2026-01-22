package com.booking.orchestration.notification.channel;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.notification.config.NotificationProperties;
import com.booking.orchestration.notification.domain.Channel;

/** SendGrid v3 mail send: `POST /v3/mail/send`, answered `202` with the message id in a header. */
@Component
@ConditionalOnProperty(name = "notification.email.provider", havingValue = "sendgrid")
class SendGridEmailSender implements ChannelSender {

  private final RestClient http;
  private final String from;

  SendGridEmailSender(RestClient.Builder builder, NotificationProperties properties) {
    var config = properties.sendgrid();
    this.from = config.from();
    this.http =
        HttpClients.build(builder, config.baseUrl().toString(), properties.httpTimeout())
            .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + config.apiKey())
            .build();
  }

  @Override
  public Channel channel() {
    return Channel.EMAIL;
  }

  @Override
  public String provider() {
    return "sendgrid";
  }

  @Override
  public String send(String recipient, String subject, String body) {
    var response =
        http.post()
            .uri("/v3/mail/send")
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                Map.of(
                    "personalizations", List.of(Map.of("to", List.of(Map.of("email", recipient)))),
                    "from", Map.of("email", from),
                    "subject", subject,
                    "content", List.of(Map.of("type", "text/plain", "value", body))))
            .retrieve()
            .toBodilessEntity();
    return response.getHeaders().getFirst("X-Message-Id");
  }
}
