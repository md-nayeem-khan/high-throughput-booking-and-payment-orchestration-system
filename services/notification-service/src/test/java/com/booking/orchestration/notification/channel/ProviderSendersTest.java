package com.booking.orchestration.notification.channel;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import com.booking.orchestration.notification.config.NotificationProperties;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

class ProviderSendersTest {

  static WireMockServer server;

  @BeforeAll
  static void start() {
    server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    server.start();
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  @BeforeEach
  void reset() {
    server.resetAll();
  }

  private NotificationProperties properties() {
    var base = URI.create(server.baseUrl());
    return new NotificationProperties(
        null,
        null,
        null,
        new NotificationProperties.SendGrid(base, "SG.key", "no-reply@example.com"),
        new NotificationProperties.Twilio(base, "AC123", "secret", "+15550001"),
        Duration.ofSeconds(20));
  }

  @Test
  void sendGridPostsTheMailWithTheApiKey() {
    server.stubFor(
        post(urlEqualTo("/v3/mail/send"))
            .willReturn(aResponse().withStatus(202).withHeader("X-Message-Id", "sg-1")));

    var id =
        new SendGridEmailSender(RestClient.builder(), properties())
            .send("u1@example.com", "Hello", "Body text");

    assertThat(id).isEqualTo("sg-1");
    server.verify(
        postRequestedFor(urlEqualTo("/v3/mail/send"))
            .withHeader("Authorization", equalTo("Bearer SG.key"))
            .withRequestBody(containing("u1@example.com"))
            .withRequestBody(containing("Body text")));
  }

  @Test
  void aSendGridServerErrorIsThrownSoTheDispatcherCanRetry() {
    server.stubFor(post(urlEqualTo("/v3/mail/send")).willReturn(aResponse().withStatus(503)));

    var sender = new SendGridEmailSender(RestClient.builder(), properties());

    assertThatThrownBy(() -> sender.send("u1@example.com", "Hello", "Body"))
        .isInstanceOf(HttpServerErrorException.class);
  }

  @Test
  void twilioPostsAFormWithBasicAuth() {
    server.stubFor(
        post(urlEqualTo("/2010-04-01/Accounts/AC123/Messages.json"))
            .willReturn(
                aResponse()
                    .withStatus(201)
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"sid\":\"SM42\"}")));

    var id = new TwilioSmsSender(RestClient.builder(), properties()).send("+15550100", null, "Hi");

    assertThat(id).isEqualTo("SM42");
    server.verify(
        postRequestedFor(urlEqualTo("/2010-04-01/Accounts/AC123/Messages.json"))
            .withHeader("Authorization", containing("Basic "))
            .withRequestBody(containing("To=%2B15550100"))
            .withRequestBody(containing("Body=Hi")));
  }

  @Test
  void theLoggingSendersDeliverToTheLogAndNameThemselves() {
    var email = new LoggingSender.Email();
    var sms = new LoggingSender.Sms();

    assertThat(email.channel())
        .isEqualTo(com.booking.orchestration.notification.domain.Channel.EMAIL);
    assertThat(sms.channel()).isEqualTo(com.booking.orchestration.notification.domain.Channel.SMS);
    assertThat(email.provider()).isEqualTo("log");
    assertThat(sms.send("+1555", null, "Hello")).startsWith("log-");
  }

  @Test
  void theProviderSendersNameThemselvesAndTheirChannel() {
    var sendGrid = new SendGridEmailSender(RestClient.builder(), properties());
    var twilio = new TwilioSmsSender(RestClient.builder(), properties());

    assertThat(sendGrid.provider()).isEqualTo("sendgrid");
    assertThat(sendGrid.channel())
        .isEqualTo(com.booking.orchestration.notification.domain.Channel.EMAIL);
    assertThat(twilio.provider()).isEqualTo("twilio");
    assertThat(twilio.channel())
        .isEqualTo(com.booking.orchestration.notification.domain.Channel.SMS);
  }

  @Test
  void propertiesFallBackToTheDocumentedDefaults() {
    var defaults = new NotificationProperties(null, null, null, null, null, null);

    assertThat(defaults.retry().maxAttempts()).isEqualTo(3);
    assertThat(defaults.retry().initialBackoff()).isEqualTo(Duration.ofSeconds(1));
    assertThat(defaults.retry().multiplier()).isEqualTo(5);
    assertThat(defaults.deadLetterTopic()).isEqualTo("notifications.DLT");
    assertThat(defaults.pendingGrace()).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void twilioWithoutAnAnswerBodyGivesNoMessageId() {
    server.stubFor(
        post(urlEqualTo("/2010-04-01/Accounts/AC123/Messages.json"))
            .willReturn(aResponse().withStatus(201)));

    assertThat(
            new TwilioSmsSender(RestClient.builder(), properties()).send("+15550100", null, "Hi"))
        .isNull();
  }
}
