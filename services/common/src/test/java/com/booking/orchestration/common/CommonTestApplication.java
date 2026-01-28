package com.booking.orchestration.common;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;

/**
 * The smallest application that the shared auto-configuration can be tried in. It has no database,
 * although a driver is on the test classpath for the outbox tests.
 */
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class CommonTestApplication {}
