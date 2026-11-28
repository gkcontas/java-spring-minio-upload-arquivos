package com.gkcontas.files.storage;

import com.gkcontas.files.domain.PayloadTooLargeException;
import com.gkcontas.files.domain.UploadRejectedException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.model.CompletedPart;

/**
 * Copies a stream of unknown length into the bucket without touching the
 * disk, as an S3 multipart upload. While up to {@code parallelParts} parts are
 * being sent, the next one is read from the client: memory is bounded by
 * {@code (parallelParts + 1) x partSize} per upload, never by the file size.
 *
 * <p>Anything that goes wrong before {@code CompleteMultipartUpload} aborts the
 * upload in {@code finally}, after the parts in flight have stopped: an
 * exception, a size or checksum mismatch, or the client disconnecting (Tomcat
 * throws on the next read). Only a crash of the process escapes it, and that
 * is what the stale multipart cleaner is for.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StreamingUploader {

    private final ObjectStorage storage;
    private final StorageProperties props;

    public record Result(long size, String sha256, String etag, int parts) {
    }

    /**
     * @param expectedSha256 optional; checked before the object becomes
     *                       visible, so a corrupted upload never exists in the bucket
     */
    public Result upload(InputStream in, String key, String contentType, long maxSize, String expectedSha256) {
        MessageDigest digest = sha256();
        int partSize = Math.toIntExact(props.partSize().toBytes());
        byte[] buffer = new byte[partSize];
        try {
            int read = readFully(in, buffer);
            checkLimit(read, maxSize);
            if (read < partSize) {
                // Fits in one part: a single PUT instead of three multipart calls.
                digest.update(buffer, 0, read);
                String sha = verify(digest, expectedSha256);
                String etag = storage.put(key, contentType, new ByteArrayInputStream(buffer, 0, read), read);
                return new Result(read, sha, etag, 1);
            }
            return multipart(in, key, contentType, maxSize, expectedSha256, digest, buffer, read);
        } catch (IOException e) {
            throw new UncheckedIOException("upload stream failed", e);
        }
    }

    private Result multipart(InputStream in, String key, String contentType, long maxSize, String expectedSha256,
                             MessageDigest digest, byte[] firstBuffer, int firstRead) throws IOException {
        String uploadId = storage.createMultipart(key, contentType);
        int partSize = firstBuffer.length;
        Semaphore inFlight = new Semaphore(props.parallelParts());
        Deque<byte[]> freeBuffers = new ArrayDeque<>();
        List<Future<CompletedPart>> parts = new ArrayList<>();
        ExecutorService senders = Executors.newVirtualThreadPerTaskExecutor();
        boolean completed = false;
        try {
            long total = 0;
            int checked = 0;
            byte[] buffer = firstBuffer;
            int read = firstRead;
            while (read > 0) {
                total += read;
                checkLimit(total, maxSize);
                digest.update(buffer, 0, read);
                acquire(inFlight);
                byte[] part = buffer;
                int length = read;
                int partNumber = parts.size() + 1;
                parts.add(senders.submit(() -> {
                    try {
                        return storage.uploadPart(key, uploadId, partNumber,
                                new ByteArrayInputStream(part, 0, length), length);
                    } finally {
                        synchronized (freeBuffers) {
                            freeBuffers.push(part);
                        }
                        inFlight.release();
                    }
                }));
                checked = failFast(parts, checked);
                if (read < partSize) {
                    break;
                }
                synchronized (freeBuffers) {
                    buffer = freeBuffers.isEmpty() ? new byte[partSize] : freeBuffers.pop();
                }
                read = readFully(in, buffer);
            }
            List<CompletedPart> done = new ArrayList<>(parts.size());
            for (Future<CompletedPart> part : parts) {
                done.add(await(part));
            }
            String sha = verify(digest, expectedSha256);
            String etag = storage.completeMultipart(key, uploadId, done);
            completed = true;
            return new Result(total, sha, etag, done.size());
        } finally {
            if (!completed) {
                parts.forEach(p -> p.cancel(true));
            }
            // close() waits for the parts still being sent: aborting while a part is
            // in flight lets that part land after the abort and stay behind.
            senders.close();
            if (!completed) {
                abortQuietly(key, uploadId);
            }
        }
    }

    /** Surfaces the first failed part without waiting for the whole file to be read. */
    private static int failFast(List<Future<CompletedPart>> parts, int checked) {
        while (checked < parts.size() && parts.get(checked).isDone()) {
            await(parts.get(checked));
            checked++;
        }
        return checked;
    }

    private static CompletedPart await(Future<CompletedPart> part) {
        try {
            return part.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("part upload failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("upload interrupted", e);
        }
    }

    private static void acquire(Semaphore semaphore) {
        try {
            semaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("upload interrupted", e);
        }
    }

    private void abortQuietly(String key, String uploadId) {
        try {
            storage.abortMultipart(key, uploadId);
            log.info("aborted multipart upload {} of {}", uploadId, key);
        } catch (RuntimeException e) {
            // Left for the stale multipart cleaner; never hide the original failure.
            log.warn("could not abort multipart upload {} of {}", uploadId, key, e);
        }
    }

    private static void checkLimit(long size, long maxSize) {
        if (size > maxSize) {
            throw new PayloadTooLargeException("file exceeds the maximum size of " + maxSize + " bytes");
        }
    }

    private static String verify(MessageDigest digest, String expected) {
        String actual = HexFormat.of().formatHex(digest.digest());
        if (expected != null && !expected.equalsIgnoreCase(actual)) {
            throw new UploadRejectedException("content does not match the declared SHA-256");
        }
        return actual;
    }

    /** InputStream.read may return fewer bytes than asked long before the end of the stream. */
    static int readFully(InputStream in, byte[] buffer) throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int n = in.read(buffer, total, buffer.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
