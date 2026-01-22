package com.booking.orchestration.notification.channel;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.notification.config.NotificationProperties;
import com.booking.orchestration.notification.domain.Channel;

/** Twilio messages: `POST /2010-04-01/Accounts/{sid}/Messages.json`, form-encoded, basic auth. */
@Component
@ConditionalOnProperty(name = "notification.sms.provider", havingValue = "twilio")
class TwilioSmsSender implements ChannelSender {

  @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
  private record Answer(String sid) {}

  private final RestClient http;
  private final String accountSid;
  private final String from;

  TwilioSmsSender(RestClient.Builder builder, NotificationProperties properties) {
    var config = properties.twilio();
    this.accountSid = config.accountSid();
    this.from = config.from();
    this.http =
        HttpClients.build(builder, config.baseUrl().toString(), properties.httpTimeout())
            .defaultHeaders(
                headers -> headers.setBasicAuth(config.accountSid(), config.authToken()))
            .build();
  }

  @Override
  public Channel channel() {
    return Channel.SMS;
  }

  @Override
  public String provider() {
    return "twilio";
  }

  @Override
  public String send(String recipient, String subject, String body) {
    var form = new LinkedMultiValueMap<String, String>();
    form.add("To", recipient);
    form.add("From", from);
    form.add("Body", body);
    var answer =
        http.post()
            .uri("/2010-04-01/Accounts/{sid}/Messages.json", accountSid)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
            .body(form)
            .retrieve()
            .body(Answer.class);
    return answer == null ? null : answer.sid();
  }
}
