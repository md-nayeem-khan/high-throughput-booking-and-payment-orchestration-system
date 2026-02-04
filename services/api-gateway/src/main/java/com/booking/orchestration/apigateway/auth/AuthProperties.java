package com.booking.orchestration.apigateway.auth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.StringUtils;

/**
 * The OAuth2 client the gateway signs users in with, at the identity provider.
 *
 * @param tokenUri the provider's token endpoint; sign-in is off without it
 * @param revocationUri the provider's RFC 7009 revocation endpoint, for sign-out
 * @param passwordGrantEnabled accept a username and password: for development and tests only, since
 *     the password then passes through the gateway
 */
@ConfigurationProperties("gateway.auth")
public record AuthProperties(
    String tokenUri,
    String revocationUri,
    String clientId,
    String clientSecret,
    boolean passwordGrantEnabled,
    @DefaultValue("5s") Duration timeout) {

  boolean enabled() {
    return StringUtils.hasText(tokenUri) && StringUtils.hasText(clientId);
  }
}
