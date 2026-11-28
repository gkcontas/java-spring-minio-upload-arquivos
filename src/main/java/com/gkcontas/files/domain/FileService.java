package com.gkcontas.files.domain;

import com.gkcontas.files.storage.ObjectStorage;
import com.gkcontas.files.storage.ObjectStorage.PresignedUpload;
import com.gkcontas.files.storage.StorageProperties;
import com.gkcontas.files.storage.StreamingUploader;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

/**
 * No method here is {@code @Transactional}: the storage calls take as long as
 * the upload, and a transaction around them would hold a pooled connection
 * for minutes. Each repository call is its own short transaction, and the
 * order of the steps is chosen so that a crash between them leaves something
 * a job can repair.
 */
@Service
@RequiredArgsConstructor
public class FileService {

    private final StoredFileRepository files;
    private final ObjectStorage storage;
    private final StreamingUploader uploader;
    private final StorageProperties props;
    private final Clock clock;

    public record InitiatedUpload(StoredFile file, PresignedUpload upload) {
    }

    /** Row first, URL after: an object can only ever arrive for a key the database knows. */
    public InitiatedUpload initiateUpload(String fileName, String contentType, long size, int retentionDays) {
        if (size > props.maxPresignedSize().toBytes()) {
            throw new PayloadTooLargeException("presigned uploads are limited to "
                    + props.maxPresignedSize().toBytes() + " bytes");
        }
        Instant now = clock.instant();
        Instant deadline = now.plus(props.uploadUrlTtl()).plus(props.uploadGrace());
        StoredFile file = files.save(StoredFile.pendingUpload(safeName(fileName), contentType, size,
                retentionDays, deadline, now));
        PresignedUpload upload = storage.presignPut(file.getObjectKey(), contentType, size, props.uploadUrlTtl());
        return new InitiatedUpload(file, upload);
    }

    /**
     * Never trusts the client's word that it uploaded: the object is checked
     * with HEAD and compared with what was declared. Idempotent, so a client
     * retrying after a timeout gets the same answer.
     */
    public StoredFile complete(UUID id) {
        StoredFile file = find(id);
        if (file.isAvailable()) {
            return file;
        }
        if (file.getStatus() != FileStatus.PENDING) {
            throw new ConflictException("upload is " + file.getStatus().name().toLowerCase());
        }
        HeadObjectResponse head = storage.head(file.getObjectKey())
                .orElseThrow(() -> new ConflictException("object has not been uploaded yet"));
        if (!matches(file, head)) {
            files.markExpired(id, clock.instant());
            throw new UploadRejectedException("uploaded object does not match the declared size or content type");
        }
        files.markAvailable(id, head.contentLength(), head.eTag(), clock.instant());
        StoredFile updated = find(id);
        if (!updated.isAvailable()) {
            throw new ConflictException("upload is " + updated.getStatus().name().toLowerCase());
        }
        return updated;
    }

    static boolean matches(StoredFile file, HeadObjectResponse head) {
        return head.contentLength() != null
                && head.contentLength().equals(file.getDeclaredSize())
                && file.getContentType().equalsIgnoreCase(head.contentType());
    }

    /**
     * Object first, row after: the bytes and the checksum are only known at
     * the end of the stream. A crash in between leaves an orphan object, which
     * the sweeper finds by age.
     */
    public StoredFile store(InputStream body, String fileName, String contentType, int retentionDays,
                            String expectedSha256, UploadMode mode) {
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        String key = StoredFile.objectKeyFor(id, now);
        StreamingUploader.Result result = uploader.upload(body, key, contentType,
                props.maxStreamedSize().toBytes(), expectedSha256);
        return files.save(StoredFile.uploaded(id, safeName(fileName), contentType, mode, retentionDays,
                result.size(), result.sha256(), result.etag(), clock.instant()));
    }

    public StoredFile find(UUID id) {
        return files.findById(id).orElseThrow(() -> new NotFoundException("file not found"));
    }

    public StoredFile findAvailable(UUID id) {
        StoredFile file = find(id);
        if (!file.isAvailable()) {
            throw new NotFoundException("file not found");
        }
        return file;
    }

    public URL downloadUrl(UUID id) {
        StoredFile file = findAvailable(id);
        return storage.presignGet(file.getObjectKey(), contentDisposition(file), file.getContentType(),
                props.downloadUrlTtl());
    }

    /** Soft delete; the purge job removes the object and keeps the row as a tombstone. */
    public void delete(UUID id) {
        StoredFile file = find(id);
        if (file.getStatus() == FileStatus.DELETED) {
            return;
        }
        if (files.markDeleted(id, clock.instant()) == 0) {
            StoredFile current = find(id);
            if (current.isLegalHold()) {
                throw new ConflictException("file is under legal hold");
            }
            if (current.getStatus() != FileStatus.DELETED) {
                throw new ConflictException("upload is " + current.getStatus().name().toLowerCase());
            }
        }
    }

    public StoredFile setLegalHold(UUID id, boolean enabled) {
        find(id);
        if (files.setLegalHold(id, enabled) == 0) {
            throw new ConflictException("legal hold applies only to available files");
        }
        return find(id);
    }

    /**
     * RFC 6266 / 5987: {@code filename*=UTF-8''...} carries any name, quotes
     * and line breaks included, without breaking the header.
     */
    public static String contentDisposition(StoredFile file) {
        return ContentDisposition.attachment()
                .filename(file.getOriginalName(), StandardCharsets.UTF_8)
                .build()
                .toString();
    }

    /** Only the last path segment of what the client calls the file. */
    static String safeName(String fileName) {
        String name = fileName.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        name = name.substring(slash + 1);
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            throw new IllegalArgumentException("fileName must name a file");
        }
        return name;
    }
}
