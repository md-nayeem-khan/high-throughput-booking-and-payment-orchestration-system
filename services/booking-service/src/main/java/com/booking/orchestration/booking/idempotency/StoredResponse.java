package com.booking.orchestration.booking.idempotency;

/** A response as stored for a key; `replayed` when it comes from an earlier request. */
public record StoredResponse(int status, String body, boolean replayed) {}
