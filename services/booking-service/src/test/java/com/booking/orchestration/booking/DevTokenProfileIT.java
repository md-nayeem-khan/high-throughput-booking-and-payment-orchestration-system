package com.booking.orchestration.booking;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/** How the service runs on a developer's machine: a local key pair and the inventory stub. */
@SpringBootTest
@ActiveProfiles({"dev-token", "stub-inventory"})
@AutoConfigureMockMvc
@Testcontainers
class DevTokenProfileIT {

  @Container @ServiceConnection
  static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

  private static final KeyPair KEYS = newKeys();

  @DynamicPropertySource
  static void publicKey(DynamicPropertyRegistry registry) throws IOException {
    var encoder = Base64.getMimeEncoder(64, new byte[] {'\n'});
    var pem =
        "-----BEGIN PUBLIC KEY-----\n"
            + encoder.encodeToString(KEYS.getPublic().getEncoded())
            + "\n-----END PUBLIC KEY-----\n";
    var file = Files.createTempFile("dev-idp", ".pem");
    file.toFile().deleteOnExit();
    Files.writeString(file, pem, StandardCharsets.US_ASCII);
    registry.add("JWT_PUBLIC_KEY_LOCATION", () -> uriOf(file));
  }

  @Autowired private MockMvc http;

  @Test
  void acceptsTokensSignedWithTheLocalKeyAndNoOthers() throws Exception {
    assertThat(statusFor(token(KEYS, "alice"))).isEqualTo(200);
    assertThat(statusFor(token(newKeys(), "alice"))).isEqualTo(401);
    assertThat(statusFor(token(KEYS, " "))).isEqualTo(401);
  }

  private int statusFor(String token) throws Exception {
    return http.perform(
            MockMvcRequestBuilders.get("/api/v1/bookings")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private static String token(KeyPair keys, String subject) throws JOSEException {
    var claims =
        new JWTClaimsSet.Builder()
            .subject(subject)
            .claim("roles", List.of("USER"))
            .expirationTime(new Date(System.currentTimeMillis() + 60_000))
            .build();
    var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
    jwt.sign(new RSASSASigner(keys.getPrivate()));
    return jwt.serialize();
  }

  private static String uriOf(Path file) {
    return file.toUri().toString();
  }

  private static KeyPair newKeys() {
    try {
      var generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return generator.generateKeyPair();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
