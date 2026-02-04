package com.booking.orchestration.apigateway;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** Signs tokens and serves the matching public key, like an OIDC provider. */
final class TestIdentityProvider {

  static final String ISSUER = "https://idp.test";

  private final WireMockServer server =
      new WireMockServer(WireMockConfiguration.options().dynamicPort());
  private final RSAKey key = newKey();

  void start() {
    server.start();
    server.stubFor(get("/jwks").willReturn(okJson(new JWKSet(key.toPublicJWK()).toString())));
  }

  void stop() {
    server.stop();
  }

  String jwksUri() {
    return server.baseUrl() + "/jwks";
  }

  /** The provider itself, for stubbing its token and revocation endpoints. */
  WireMockServer server() {
    return server;
  }

  String tokenFor(String user) {
    return token(claims -> claims.subject(user));
  }

  String tokenFor(String subject, String... roles) {
    return token(claims -> claims.subject(subject).claim("roles", List.of(roles)));
  }

  String token(Consumer<JWTClaimsSet.Builder> customizer) {
    return sign(key, customizer);
  }

  /** Claims the real key's id but is signed with another key. */
  String forgedTokenFor(String user) {
    return sign(newKey(), claims -> claims.subject(user));
  }

  private static String sign(RSAKey signingKey, Consumer<JWTClaimsSet.Builder> customizer) {
    var claims =
        new JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .expirationTime(Date.from(Instant.now().plusSeconds(900)));
    customizer.accept(claims);
    try {
      var jwt =
          new SignedJWT(
              new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
              claims.build());
      jwt.sign(new RSASSASigner(signingKey));
      return jwt.serialize();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  private static RSAKey newKey() {
    try {
      return new RSAKeyGenerator(2048).keyID("test-key").generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }
}
