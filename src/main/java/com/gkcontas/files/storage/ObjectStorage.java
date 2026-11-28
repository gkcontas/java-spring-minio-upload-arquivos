package com.gkcontas.files.storage;

import java.io.InputStream;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.MultipartUpload;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;

/** Thin wrapper over the S3 API: everything bucket-specific in one place. */
@Component
@RequiredArgsConstructor
public class ObjectStorage {

    /** DeleteObjects accepts at most 1000 keys per call. */
    public static final int MAX_DELETE_BATCH = 1000;

    private final S3Client s3;
    private final S3Presigner presigner;
    private final StorageProperties props;

    public record PresignedUpload(URL url, String method, Map<String, List<String>> requiredHeaders, Instant expiresAt) {
    }

    /**
     * Everything set on the request becomes a signed header the client must
     * send exactly: the type, the exact length (a presigned PUT has no size
     * limit otherwise) and {@code If-None-Match: *}, so the URL cannot
     * overwrite the object once it exists.
     */
    public PresignedUpload presignPut(String key, String contentType, long contentLength, Duration ttl) {
        PresignedPutObjectRequest presigned = presigner.presignPutObject(r -> r
                .signatureDuration(ttl)
                .putObjectRequest(p -> p
                        .bucket(props.bucket())
                        .key(key)
                        .contentType(contentType)
                        .contentLength(contentLength)
                        .ifNoneMatch("*")));
        return new PresignedUpload(presigned.url(), presigned.httpRequest().method().name(),
                presigned.signedHeaders(), presigned.expiration());
    }

    /** {@code response-content-disposition} makes the storage send the original name. */
    public URL presignGet(String key, String contentDisposition, String contentType, Duration ttl) {
        return presigner.presignGetObject(r -> r
                        .signatureDuration(ttl)
                        .getObjectRequest(g -> g
                                .bucket(props.bucket())
                                .key(key)
                                .responseContentDisposition(contentDisposition)
                                .responseContentType(contentType)))
                .url();
    }

    public Optional<HeadObjectResponse> head(String key) {
        try {
            return Optional.of(s3.headObject(h -> h.bucket(props.bucket()).key(key)));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /** The caller owns the stream: not closing it leaks a pooled HTTP connection. */
    public ResponseInputStream<GetObjectResponse> get(String key, String range) {
        GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(props.bucket()).key(key);
        if (range != null) {
            request.range(range);
        }
        return s3.getObject(request.build());
    }

    public String put(String key, String contentType, InputStream body, long length) {
        return s3.putObject(p -> p.bucket(props.bucket()).key(key).contentType(contentType).contentLength(length),
                RequestBody.fromInputStream(body, length)).eTag();
    }

    public String createMultipart(String key, String contentType) {
        return s3.createMultipartUpload(c -> c.bucket(props.bucket()).key(key).contentType(contentType)).uploadId();
    }

    public CompletedPart uploadPart(String key, String uploadId, int partNumber, InputStream body, long length) {
        String etag = s3.uploadPart(u -> u.bucket(props.bucket()).key(key).uploadId(uploadId)
                        .partNumber(partNumber).contentLength(length),
                RequestBody.fromInputStream(body, length)).eTag();
        return CompletedPart.builder().partNumber(partNumber).eTag(etag).build();
    }

    public String completeMultipart(String key, String uploadId, List<CompletedPart> parts) {
        return s3.completeMultipartUpload(c -> c.bucket(props.bucket()).key(key).uploadId(uploadId)
                .multipartUpload(m -> m.parts(parts))).eTag();
    }

    public void abortMultipart(String key, String uploadId) {
        s3.abortMultipartUpload(a -> a.bucket(props.bucket()).key(key).uploadId(uploadId));
    }

    /** Multipart uploads started but never completed nor aborted: invisible to ListObjects. */
    public List<MultipartUpload> listMultipartUploads() {
        List<MultipartUpload> uploads = new ArrayList<>();
        s3.listMultipartUploadsPaginator(l -> l.bucket(props.bucket())).forEach(page -> uploads.addAll(page.uploads()));
        return uploads;
    }

    public long uploadedBytes(String key, String uploadId) {
        return s3.listPartsPaginator(l -> l.bucket(props.bucket()).key(key).uploadId(uploadId)).stream()
                .flatMap(page -> page.parts().stream())
                .mapToLong(Part::size)
                .sum();
    }

    public void listObjects(String prefix, java.util.function.Consumer<List<S3Object>> pageConsumer) {
        s3.listObjectsV2Paginator(l -> l.bucket(props.bucket()).prefix(prefix).maxKeys(MAX_DELETE_BATCH))
                .forEach(page -> pageConsumer.accept(page.contents()));
    }

    /**
     * Deletes up to 1000 keys in one call and returns the ones that are gone.
     * Deleting a key that does not exist succeeds: deletion is idempotent,
     * which is what makes "object first, row after" safe to retry.
     */
    public Set<String> deleteBatch(List<String> keys) {
        if (keys.size() > MAX_DELETE_BATCH) {
            throw new IllegalArgumentException("at most " + MAX_DELETE_BATCH + " keys per DeleteObjects call");
        }
        DeleteObjectsResponse response = s3.deleteObjects(d -> d.bucket(props.bucket()).delete(del -> del
                .quiet(false)
                .objects(keys.stream().map(k -> ObjectIdentifier.builder().key(k).build()).toList())));
        Set<String> deleted = new HashSet<>();
        response.deleted().forEach(d -> deleted.add(d.key()));
        return deleted;
    }

    public void delete(String key) {
        s3.deleteObject(d -> d.bucket(props.bucket()).key(key));
    }
}
