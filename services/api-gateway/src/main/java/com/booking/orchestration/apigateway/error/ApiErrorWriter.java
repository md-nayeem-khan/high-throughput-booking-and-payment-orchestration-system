package com.booking.orchestration.apigateway.error;

import java.net.URI;

import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.booking.orchestration.apigateway.filter.RequestIdFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Writes RFC 7807 responses in the shape docs/api-contract.md defines. */
@Component
@RequiredArgsConstructor
public class ApiErrorWriter {

  private static final String TYPE_PREFIX = "https://api.example.com/errors/";

  private final ObjectMapper json;

  public Mono<Void> write(ServerWebExchange exchange, ErrorCode code, String detail) {
    var problem = ProblemDetail.forStatusAndDetail(code.getStatus(), detail);
    problem.setType(URI.create(TYPE_PREFIX + code.slug()));
    problem.setTitle(code.getTitle());
    problem.setInstance(URI.create(exchange.getRequest().getURI().getRawPath()));
    problem.setProperty("code", code.name());
    problem.setProperty("requestId", exchange.getAttribute(RequestIdFilter.ATTRIBUTE));
    problem.setProperty("retryable", code.isRetryable());

    byte[] body;
    try {
      body = json.writeValueAsBytes(problem);
    } catch (JsonProcessingException e) {
      return Mono.error(e);
    }
    var response = exchange.getResponse();
    response.setStatusCode(code.getStatus());
    response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
    response.getHeaders().setContentLength(body.length);
    return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
  }
}
