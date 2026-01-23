package com.booking.orchestration.common.idempotency;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** Implements {@link Idempotent}. */
@Slf4j
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class IdempotencyAspect {

  static final String REPLAY_HEADER = "Idempotent-Replay";
  private static final int MAX_KEY_LENGTH = 100;

  /** The headers worth giving back with a replayed response. */
  private static final String[] KEPT_HEADERS = {
    HttpHeaders.CONTENT_TYPE, HttpHeaders.LOCATION, HttpHeaders.ETAG, HttpHeaders.RETRY_AFTER
  };

  private final IdempotencyService service;
  private final ObjectMapper json;

  public IdempotencyAspect(IdempotencyService service, ObjectMapper json) {
    this.service = service;
    this.json = json;
  }

  @Around("@annotation(idempotent)")
  public Object around(ProceedingJoinPoint call, Idempotent idempotent) throws Throwable {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (!(attributes instanceof ServletRequestAttributes servlet)) {
      return call.proceed();
    }
    var request = servlet.getRequest();
    var key = request.getHeader(idempotent.header());
    if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
      // The method reports a missing or unusable key in its own way
      return call.proceed();
    }
    var method = ((MethodSignature) call.getSignature()).getMethod();
    var scope = scopeOf(request, method.toGenericString());
    var requestHash = hashOf(method.getName(), call.getArgs());
    if (requestHash == null) {
      return call.proceed();
    }

    var outcome = service.begin(scope, key, requestHash);
    switch (outcome.state()) {
      case COMPLETED:
        return replay(outcome.result(), method.getReturnType(), method.getGenericReturnType());
      case NEW:
        return runAndStore(call, scope, key, requestHash);
      default:
        // Running, a different request, or no Redis: the method's own record decides
        return call.proceed();
    }
  }

  private Object runAndStore(ProceedingJoinPoint call, String scope, String key, String hash)
      throws Throwable {
    var finished = false;
    try {
      var result = call.proceed();
      var stored = toStored(result);
      if (stored != null) {
        service.complete(scope, key, hash, stored);
        finished = true;
      }
      return result;
    } finally {
      if (!finished) {
        service.release(scope, key);
      }
    }
  }

  private StoredResult toStored(Object result) {
    if (result instanceof ResponseEntity<?> entity) {
      // 202 says the work is not finished, so a repeat must be allowed to carry on with it
      if (!entity.getStatusCode().is2xxSuccessful() || entity.getStatusCode().value() == 202) {
        return null;
      }
      var headers = new LinkedHashMap<String, String>();
      for (var name : KEPT_HEADERS) {
        var value = entity.getHeaders().getFirst(name);
        if (value != null) {
          headers.put(name, value);
        }
      }
      return body(entity.getStatusCode().value(), headers, entity.getBody());
    }
    return result == null ? null : body(200, Map.of(), result);
  }

  private StoredResult body(int status, Map<String, String> headers, Object body) {
    try {
      if (body == null) {
        return new StoredResult(status, headers, null, true);
      }
      return body instanceof String text
          ? new StoredResult(status, headers, text, true)
          : new StoredResult(status, headers, json.writeValueAsString(body), false);
    } catch (JsonProcessingException e) {
      log.warn("A response could not be kept for replay: {}", e.toString());
      return null;
    }
  }

  private Object replay(StoredResult stored, Class<?> returns, java.lang.reflect.Type generic)
      throws JsonProcessingException {
    if (ResponseEntity.class.isAssignableFrom(returns)) {
      var builder = ResponseEntity.status(HttpStatusCode.valueOf(stored.status()));
      stored.headers().forEach(builder::header);
      builder.header(REPLAY_HEADER, "true");
      if (stored.body() == null) {
        return builder.build();
      }
      return builder.body(stored.text() ? stored.body() : json.readTree(stored.body()));
    }
    return stored.text()
        ? stored.body()
        : json.readValue(stored.body(), json.constructType(generic));
  }

  private static String scopeOf(HttpServletRequest request, String operation) {
    var user = request.getUserPrincipal();
    return (user == null ? "anonymous" : user.getName()) + "\n" + operation;
  }

  /** The arguments that make a request what it is: the body, path and parameters, not plumbing. */
  private String hashOf(String operation, Object[] args) {
    try {
      var significant =
          Arrays.stream(args)
              .filter(
                  arg ->
                      !(arg instanceof ServletRequest
                          || arg instanceof ServletResponse
                          || arg instanceof java.security.Principal))
              .collect(Collectors.toList());
      return IdempotencyService.sha256(operation + "\n" + json.writeValueAsString(significant));
    } catch (JsonProcessingException e) {
      log.warn(
          "A request could not be fingerprinted, so it is not checked for replay: {}",
          e.toString());
      return null;
    }
  }
}
