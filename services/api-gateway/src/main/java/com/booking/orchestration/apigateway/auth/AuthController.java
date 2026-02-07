package com.booking.orchestration.apigateway.auth;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import com.booking.orchestration.apigateway.error.ErrorCode;
import com.booking.orchestration.apigateway.error.GatewayException;

import io.netty.channel.ChannelOption;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/**
 * Issues tokens through the identity provider, so clients need to know only the gateway. Access
 * tokens live 15 minutes; the refresh token gets new ones, and is replaced on each use.
 */
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = "Authentication")
class AuthController {

  private static final String PROBLEM = "application/problem+json";

  /** What a client gets of the provider's answer: the ID token and session state stay behind. */
  private static final List<String> TOKEN_FIELDS =
      List.of(
          "access_token",
          "token_type",
          "expires_in",
          "refresh_token",
          "refresh_expires_in",
          "scope");

  private static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT =
      new ParameterizedTypeReference<>() {};

  /**
   * One of three ways to sign in: an authorization code with its PKCE verifier (apps), a partner's
   * client credentials (server to server), or a username and password (development only).
   */
  record TokenRequest(
      @Size(max = 2048) String code,
      @Size(max = 256) String codeVerifier,
      @Size(max = 2048) String redirectUri,
      @Size(max = 256) String clientId,
      @Size(max = 256) String clientSecret,
      @Size(max = 256) String username,
      @Size(max = 256) String password) {}

  record RefreshRequest(@NotBlank @Size(max = 8192) String refreshToken) {}

  private final AuthProperties properties;
  private final WebClient http;

  AuthController(AuthProperties properties, WebClient.Builder builder) {
    this.properties = properties;
    var client =
        HttpClient.create()
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) properties.timeout().toMillis())
            .responseTimeout(properties.timeout());
    this.http = builder.clientConnector(new ReactorClientHttpConnector(client)).build();
  }

  @PostMapping("/token")
  @Operation(summary = "Sign in: exchange a code, client credentials or a password for tokens")
  @ApiResponse(responseCode = "200", description = "The tokens; Cache-Control: no-store")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED: no usable grant in the body",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "401",
      description = "UNAUTHENTICATED: the identity provider refused",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: sign-in is not configured",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "429",
      description = "RATE_LIMITED: 20 a minute per IP",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE: the identity provider cannot be reached",
      content = @Content(mediaType = PROBLEM))
  Mono<ResponseEntity<Map<String, Object>>> token(@Valid @RequestBody TokenRequest body) {
    var form = new LinkedMultiValueMap<String, String>();
    var clientId = properties.clientId();
    var clientSecret = properties.clientSecret();
    if (StringUtils.hasText(body.code())) {
      require(body.codeVerifier(), "codeVerifier");
      require(body.redirectUri(), "redirectUri");
      form.add("grant_type", "authorization_code");
      form.add("code", body.code());
      form.add("code_verifier", body.codeVerifier());
      form.add("redirect_uri", body.redirectUri());
    } else if (StringUtils.hasText(body.clientId())) {
      // A partner authenticates as its own client, not as the gateway
      require(body.clientSecret(), "clientSecret");
      form.add("grant_type", "client_credentials");
      clientId = body.clientId();
      clientSecret = body.clientSecret();
    } else if (StringUtils.hasText(body.username())) {
      if (!properties.passwordGrantEnabled()) {
        throw new GatewayException(
            ErrorCode.VALIDATION_FAILED,
            "Password sign-in is turned off; use the authorization code flow.");
      }
      require(body.password(), "password");
      form.add("grant_type", "password");
      form.add("username", body.username());
      form.add("password", body.password());
    } else {
      throw new GatewayException(
          ErrorCode.VALIDATION_FAILED, "Send a code, client credentials, or a username.");
    }
    return tokens(clientId, clientSecret, form);
  }

  @PostMapping("/refresh")
  @Operation(summary = "Get a new access token; the refresh token is replaced too")
  @ApiResponse(
      responseCode = "200",
      description = "New tokens; the old refresh token stops working")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "401",
      description = "UNAUTHENTICATED: the refresh token is expired, revoked or already used",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "429",
      description = "RATE_LIMITED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE",
      content = @Content(mediaType = PROBLEM))
  Mono<ResponseEntity<Map<String, Object>>> refresh(@Valid @RequestBody RefreshRequest body) {
    var form = new LinkedMultiValueMap<String, String>();
    form.add("grant_type", "refresh_token");
    form.add("refresh_token", body.refreshToken());
    return tokens(properties.clientId(), properties.clientSecret(), form);
  }

  @PostMapping("/logout")
  @Operation(summary = "Sign out: the refresh token stops working at once")
  @ApiResponse(responseCode = "204", description = "Signed out")
  @ApiResponse(
      responseCode = "400",
      description = "VALIDATION_FAILED",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "404",
      description = "NOT_FOUND: sign-out is not configured",
      content = @Content(mediaType = PROBLEM))
  @ApiResponse(
      responseCode = "503",
      description = "SERVICE_UNAVAILABLE",
      content = @Content(mediaType = PROBLEM))
  Mono<ResponseEntity<Void>> logout(@Valid @RequestBody RefreshRequest body) {
    requireEnabled();
    if (!StringUtils.hasText(properties.revocationUri())) {
      throw new GatewayException(ErrorCode.NOT_FOUND, "Sign-out is not configured.");
    }
    var form = new LinkedMultiValueMap<String, String>();
    form.add("token", body.refreshToken());
    form.add("token_type_hint", "refresh_token");
    return post(properties.revocationUri(), properties.clientId(), properties.clientSecret(), form)
        .exchangeToMono(
            response ->
                response.statusCode().is2xxSuccessful()
                    ? response.releaseBody().thenReturn(ResponseEntity.noContent().<Void>build())
                    : refused(response));
  }

  private Mono<ResponseEntity<Map<String, Object>>> tokens(
      String clientId, String clientSecret, MultiValueMap<String, String> form) {
    requireEnabled();
    return post(properties.tokenUri(), clientId, clientSecret, form)
        .exchangeToMono(
            response ->
                response.statusCode().is2xxSuccessful()
                    ? response
                        .bodyToMono(JSON_OBJECT)
                        .map(
                            tokens ->
                                ResponseEntity.ok()
                                    // RFC 6749 5.1: tokens must not be cached
                                    .cacheControl(CacheControl.noStore())
                                    .header("Pragma", "no-cache")
                                    .body(onlyTokens(tokens)))
                    : refused(response));
  }

  private WebClient.RequestHeadersSpec<?> post(
      String uri, String clientId, String clientSecret, MultiValueMap<String, String> form) {
    return http.post()
        .uri(uri)
        .headers(
            headers -> {
              if (StringUtils.hasText(clientSecret)) {
                headers.setBasicAuth(clientId, clientSecret, StandardCharsets.UTF_8);
              } else {
                form.add("client_id", clientId); // a public client
              }
            })
        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
        .body(BodyInserters.fromFormData(form));
  }

  /** The provider said no: bad credentials, an expired code or a used refresh token. */
  private static <T> Mono<T> refused(ClientResponse response) {
    var status = response.statusCode();
    var rejected =
        status.isSameCodeAs(HttpStatus.BAD_REQUEST) || status.isSameCodeAs(HttpStatus.UNAUTHORIZED);
    return response
        .releaseBody()
        .then(
            Mono.error(
                rejected
                    ? new GatewayException(
                        ErrorCode.UNAUTHENTICATED,
                        "The credentials, code or refresh token were not accepted.")
                    : new GatewayException(
                        ErrorCode.SERVICE_UNAVAILABLE,
                        "The identity provider is not available. Retry later.")));
  }

  private static Map<String, Object> onlyTokens(Map<String, Object> answer) {
    var tokens = new LinkedHashMap<String, Object>();
    for (var field : TOKEN_FIELDS) {
      if (answer.containsKey(field)) {
        tokens.put(field, answer.get(field));
      }
    }
    return tokens;
  }

  private void requireEnabled() {
    if (!properties.enabled()) {
      throw new GatewayException(ErrorCode.NOT_FOUND, "Sign-in is not configured.");
    }
  }

  private static void require(String value, String field) {
    if (!StringUtils.hasText(value)) {
      throw new GatewayException(ErrorCode.VALIDATION_FAILED, field + " is required.");
    }
  }
}
