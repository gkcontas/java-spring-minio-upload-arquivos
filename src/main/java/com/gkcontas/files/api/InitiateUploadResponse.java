package com.gkcontas.files.api;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** {@code headers} must be sent exactly as given: they are part of the signature. */
public record InitiateUploadResponse(
        UUID fileId,
        String uploadUrl,
        String method,
        Map<String, String> headers,
        Instant expiresAt) {
}
