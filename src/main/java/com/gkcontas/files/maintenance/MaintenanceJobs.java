package com.gkcontas.files.maintenance;

import com.gkcontas.files.domain.StoredFile;
import com.gkcontas.files.domain.StoredFileRepository;
import com.gkcontas.files.storage.ObjectStorage;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.MultipartUpload;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * The repairs that keep bucket and database consistent. Each one is safe to
 * run twice and safe to run concurrently with the API: state changes are
 * conditional updates, and deleting an object that is already gone succeeds.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@EnableConfigurationProperties(MaintenanceProperties.class)
public class MaintenanceJobs {

    private final StoredFileRepository files;
    private final ObjectStorage storage;
    private final MaintenanceProperties props;
    private final Clock clock;

    public record ReconcileResult(int available, int expired) {
    }

    public record PurgeResult(int retentionExpired, int objectsRemoved, int deleteCalls, long elapsedMs) {
    }

    public record SweepResult(int scanned, int orphansRemoved) {
    }

    public record MultipartResult(int aborted, long bytesReclaimed) {
    }

    /**
     * Presigned uploads whose URL (plus grace) expired without a successful
     * complete. The client may have uploaded and closed the tab before calling
     * complete: the object decides, not the missing call.
     */
    public ReconcileResult reconcilePending() {
        int available = 0;
        int expired = 0;
        Instant now = clock.instant();
        List<StoredFile> batch;
        do {
            batch = files.findPendingPastDeadline(now, Limit.of(props.reconcileBatchSize()));
            for (StoredFile file : batch) {
                HeadObjectResponse head = storage.head(file.getObjectKey()).orElse(null);
                if (head != null && head.contentLength().equals(file.getDeclaredSize())
                        && file.getContentType().equalsIgnoreCase(head.contentType())) {
                    available += files.markAvailable(file.getId(), head.contentLength(), head.eTag(), now);
                } else {
                    // A mismatching object stays until the purge removes it with the other EXPIRED rows.
                    expired += files.markExpired(file.getId(), now);
                }
            }
        } while (batch.size() == props.reconcileBatchSize());
        log.info("reconcile: {} available, {} expired", available, expired);
        return new ReconcileResult(available, expired);
    }

    /**
     * Retention first flips rows (never under legal hold) to DELETED; then the
     * objects of DELETED and EXPIRED rows are removed, object before the
     * marker: a crash in between only repeats an idempotent delete.
     */
    public PurgeResult purge() {
        long start = System.nanoTime();
        Instant now = clock.instant();
        int retentionExpired = files.expireRetention(now);
        int removed = 0;
        int calls = 0;
        List<StoredFile> batch;
        do {
            batch = files.findObjectsToRemove(Limit.of(props.deleteBatchSize()));
            List<String> keys = batch.stream().map(StoredFile::getObjectKey).toList();
            if (keys.isEmpty()) {
                break;
            }
            Set<String> deleted;
            if (props.deleteBatchSize() == 1) {
                storage.delete(keys.getFirst());
                deleted = Set.of(keys.getFirst());
            } else {
                deleted = storage.deleteBatch(keys);
            }
            calls++;
            if (deleted.isEmpty()) {
                log.warn("purge made no progress, {} keys could not be deleted", keys.size());
                break;
            }
            removed += files.markObjectsRemoved(deleted, now);
        } while (batch.size() == props.deleteBatchSize());
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        log.info("purge: {} past retention, {} objects removed in {} calls, {} ms",
                retentionExpired, removed, calls, elapsed);
        return new PurgeResult(retentionExpired, removed, calls, elapsed);
    }

    /**
     * Objects in the bucket that no row knows about, older than the minimum
     * age. Scans the whole prefix page by page (1000 keys, one IN query each);
     * on a bucket with millions of objects this is what S3 Inventory or event
     * notifications replace.
     */
    public SweepResult sweepOrphans() {
        Instant cutoff = clock.instant().minus(props.orphanMinAge());
        AtomicInteger scanned = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();
        storage.listObjects("files/", page -> {
            scanned.addAndGet(page.size());
            List<String> oldKeys = page.stream()
                    .filter(o -> o.lastModified().isBefore(cutoff))
                    .map(S3Object::key)
                    .toList();
            if (oldKeys.isEmpty()) {
                return;
            }
            Set<String> orphans = new HashSet<>(oldKeys);
            files.findExistingKeys(oldKeys).forEach(orphans::remove);
            if (!orphans.isEmpty()) {
                removed.addAndGet(storage.deleteBatch(List.copyOf(orphans)).size());
            }
        });
        log.info("sweep: {} objects scanned, {} orphans removed", scanned.get(), removed.get());
        return new SweepResult(scanned.get(), removed.get());
    }

    /** Parts of uploads that were never completed: billed, but listed nowhere else. */
    public MultipartResult abortStaleMultipartUploads() {
        Instant cutoff = clock.instant().minus(props.staleMultipartAge());
        int aborted = 0;
        AtomicLong bytes = new AtomicLong();
        for (MultipartUpload upload : storage.listMultipartUploads()) {
            if (upload.initiated().isBefore(cutoff)) {
                bytes.addAndGet(storage.uploadedBytes(upload.key(), upload.uploadId()));
                storage.abortMultipart(upload.key(), upload.uploadId());
                aborted++;
            }
        }
        log.info("multipart: {} stale uploads aborted, {} bytes reclaimed", aborted, bytes.get());
        return new MultipartResult(aborted, bytes.get());
    }
}
