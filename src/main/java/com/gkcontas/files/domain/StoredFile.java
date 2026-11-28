package com.gkcontas.files.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Metadata of a file whose bytes live in the bucket. State transitions that
 * can race with a job (complete x reconcile, delete x purge) are conditional
 * UPDATEs in {@link StoredFileRepository}, not setters on a loaded entity.
 */
@Entity
@Table(name = "stored_file")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StoredFile {

    @Id
    private UUID id;

    @Column(name = "object_key", nullable = false, updatable = false)
    private String objectKey;

    @Column(name = "original_name", nullable = false)
    private String originalName;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "declared_size")
    private Long declaredSize;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "sha256")
    private String sha256;

    @Column(name = "etag")
    private String etag;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FileStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "upload_mode", nullable = false, updatable = false)
    private UploadMode uploadMode;

    @Column(name = "retain_until", nullable = false)
    private Instant retainUntil;

    @Column(name = "legal_hold", nullable = false)
    private boolean legalHold;

    @Column(name = "upload_deadline")
    private Instant uploadDeadline;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "object_removed_at")
    private Instant objectRemovedAt;

    private StoredFile(UUID id, String originalName, String contentType, UploadMode mode,
                       int retentionDays, Instant now) {
        this.id = id;
        this.objectKey = objectKeyFor(id, now);
        this.originalName = originalName;
        this.contentType = contentType;
        this.uploadMode = mode;
        this.retainUntil = now.plusSeconds(86_400L * retentionDays);
        this.createdAt = now;
    }

    /** Row written before the client receives the presigned URL. */
    public static StoredFile pendingUpload(String originalName, String contentType, long declaredSize,
                                           int retentionDays, Instant uploadDeadline, Instant now) {
        StoredFile file = new StoredFile(UUID.randomUUID(), originalName, contentType,
                UploadMode.PRESIGNED, retentionDays, now);
        file.declaredSize = declaredSize;
        file.status = FileStatus.PENDING;
        file.uploadDeadline = uploadDeadline;
        return file;
    }

    /**
     * Row for an upload that went through the application: written only after
     * the object is complete, because the bytes and the checksum are already
     * known. A crash before this insert leaves an orphan object, which the
     * sweeper removes by age.
     */
    public static StoredFile uploaded(UUID id, String originalName, String contentType, UploadMode mode,
                                      int retentionDays, long size, String sha256, String etag, Instant now) {
        StoredFile file = new StoredFile(id, originalName, contentType, mode, retentionDays, now);
        file.status = FileStatus.AVAILABLE;
        file.sizeBytes = size;
        file.sha256 = sha256;
        file.etag = etag;
        file.completedAt = now;
        return file;
    }

    /**
     * The key never contains the user's file name: no path traversal, no
     * collisions between users, no encoding surprises. The date prefix keeps
     * listings by age cheap for the sweeper.
     */
    public static String objectKeyFor(UUID id, Instant now) {
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        return "files/%d/%02d/%02d/%s".formatted(day.getYear(), day.getMonthValue(), day.getDayOfMonth(), id);
    }

    public boolean isAvailable() {
        return status == FileStatus.AVAILABLE;
    }
}
