package com.gkcontas.files.api;

import com.gkcontas.files.domain.StoredFile;
import java.time.Instant;
import java.util.UUID;

public record FileResponse(
        UUID id,
        String fileName,
        String contentType,
        Long sizeBytes,
        String sha256,
        String etag,
        String status,
        String uploadMode,
        Instant retainUntil,
        boolean legalHold,
        Instant createdAt,
        Instant completedAt) {

    static FileResponse from(StoredFile f) {
        return new FileResponse(f.getId(), f.getOriginalName(), f.getContentType(), f.getSizeBytes(),
                f.getSha256(), f.getEtag(), f.getStatus().name(), f.getUploadMode().name(), f.getRetainUntil(),
                f.isLegalHold(), f.getCreatedAt(), f.getCompletedAt());
    }
}
