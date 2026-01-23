package com.booking.orchestration.common.idempotency;

import java.util.Map;

/**
 * A finished response, as kept for replay.
 *
 * @param text true if the body is plain text to send as it is, false if it is JSON
 */
public record StoredResult(int status, Map<String, String> headers, String body, boolean text) {

  public StoredResult {
    headers = Map.copyOf(headers);
  }
}
