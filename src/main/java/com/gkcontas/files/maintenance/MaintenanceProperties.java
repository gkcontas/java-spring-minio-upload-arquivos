package com.gkcontas.files.maintenance;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param deleteBatchSize keys per DeleteObjects call (max 1000); 1 deletes one object per request
 * @param orphanMinAge    an object without a row is only an orphan after this age: a streamed
 *                        upload writes the object before the row
 * @param staleMultipartAge multipart uploads started before this are abandoned; MinIO also
 *                        expires them itself (24 h by default), AWS S3 only with a lifecycle rule
 */
@ConfigurationProperties("files.maintenance")
public record MaintenanceProperties(
        boolean scheduled,
        int deleteBatchSize,
        int reconcileBatchSize,
        Duration orphanMinAge,
        Duration staleMultipartAge) {

    public MaintenanceProperties {
        if (deleteBatchSize < 1 || deleteBatchSize > 1000) {
            throw new IllegalArgumentException("files.maintenance.delete-batch-size must be between 1 and 1000");
        }
    }
}
