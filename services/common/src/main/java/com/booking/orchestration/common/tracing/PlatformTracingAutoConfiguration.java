package com.booking.orchestration.common.tracing;

import jakarta.servlet.Filter;

import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.client.RestClient;

/**
 * The correlation id of the request in the logs, and in the calls the service makes. The trace
 * context itself (W3C {@code traceparent}, also in Kafka headers) is carried by the Micrometer
 * observation that Spring Boot switches on for servlets, RestClient and Kafka.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = Type.SERVLET)
@ConditionalOnClass({Filter.class, RestClient.class})
public class PlatformTracingAutoConfiguration {

  @Bean
  @ConditionalOnMissingBean(CorrelationIdFilter.class)
  FilterRegistrationBean<CorrelationIdFilter> correlationIdFilter() {
    var registration = new FilterRegistrationBean<>(new CorrelationIdFilter());
    // Early, so that even the log lines of the security filters carry the id
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    return registration;
  }

  /** Passes the id of the request being served on to the service it calls. */
  @Bean
  RestClientCustomizer correlationIdPropagation() {
    return builder ->
        builder.requestInterceptor(
            (request, body, execution) -> {
              var id = MDC.get(CorrelationIdFilter.MDC_KEY);
              if (id != null && !request.getHeaders().containsKey(CorrelationIdFilter.HEADER)) {
                request.getHeaders().set(CorrelationIdFilter.HEADER, id);
              }
              return execution.execute(request, body);
            });
  }
}
