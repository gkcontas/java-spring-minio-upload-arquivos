package com.gkcontas.files.storage;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * @param endpoint         where the application reaches the storage (may be an internal host)
 * @param publicEndpoint   where clients reach it; presigned URLs are signed for this host,
 *                         because the Host header is part of the signature
 * @param uploadUrlTtl     how long a presigned PUT is accepted by the storage
 * @param uploadGrace      extra time after the URL expires before the reconciler gives up:
 *                         the signature is checked when the PUT starts, a large upload
 *                         started just before expiry finishes after it
 * @param partSize         S3 multipart part size; 5 MB minimum (except the last part), 10 000
 *                         parts maximum, so 8 MB caps one object at ~78 GB
 * @param parallelParts    parts of one streamed upload in flight at the same time; the upload
 *                         holds (parallelParts + 1) part buffers; with 1, the next part is still
 *                         read from the client while the previous one is being sent
 */
@ConfigurationProperties("files.storage")
public record StorageProperties(
        URI endpoint,
        URI publicEndpoint,
        String region,
        String accessKey,
        String secretKey,
        String bucket,
        Duration uploadUrlTtl,
        Duration uploadGrace,
        Duration downloadUrlTtl,
        DataSize partSize,
        DataSize maxPresignedSize,
        DataSize maxStreamedSize,
        int maxConnections,
        int parallelParts) {

    public static final long MIN_PART_SIZE = 5L * 1024 * 1024;

    public StorageProperties {
        if (partSize.toBytes() < MIN_PART_SIZE) {
            throw new IllegalArgumentException("files.storage.part-size must be at least 5MB");
        }
        if (parallelParts < 1 || parallelParts > 16) {
            throw new IllegalArgumentException("files.storage.parallel-parts must be between 1 and 16");
        }
    }
}
