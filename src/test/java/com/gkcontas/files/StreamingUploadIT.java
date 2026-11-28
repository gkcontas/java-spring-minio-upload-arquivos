package com.gkcontas.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.gkcontas.files.domain.PayloadTooLargeException;
import com.gkcontas.files.storage.ObjectStorage;
import com.gkcontas.files.storage.StorageProperties;
import com.gkcontas.files.storage.StreamingUploader;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class StreamingUploadIT extends IntegrationTestBase {

    private static final int MB = 1024 * 1024;

    @Autowired
    StreamingUploader uploader;

    @Autowired
    S3Client s3;

    @Autowired
    S3Presigner presigner;

    @Autowired
    StorageProperties props;

    private StorageProperties withParallelParts(int parallelParts) {
        return new StorageProperties(props.endpoint(), props.publicEndpoint(), props.region(), props.accessKey(),
                props.secretKey(), props.bucket(), props.uploadUrlTtl(), props.uploadGrace(), props.downloadUrlTtl(),
                props.partSize(), props.maxPresignedSize(), props.maxStreamedSize(), props.maxConnections(),
                parallelParts);
    }

    @BeforeEach
    void noLeftoverMultipartUploads() {
        storage.listMultipartUploads().forEach(u -> storage.abortMultipart(u.key(), u.uploadId()));
    }

    @Test
    void smallFileIsASinglePutWithAPlainEtag() {
        byte[] content = "hello, storage".getBytes(StandardCharsets.UTF_8);
        JsonNode file = streamOk("hello.txt", content);

        assertThat(file.get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(file.get("uploadMode").asText()).isEqualTo("STREAMED");
        assertThat(file.get("sizeBytes").asLong()).isEqualTo(content.length);
        assertThat(file.get("sha256").asText()).isEqualTo(sha256(content));
        assertThat(file.get("etag").asText()).doesNotContain("-");
    }

    /** 12 MB with 5 MB parts: 5 + 5 + 2. The ETag is not an MD5 of the content. */
    @Test
    void largeFileGoesAsMultipartAndItsEtagIsNotAChecksum() {
        byte[] content = randomBytes(12 * MB, 7);
        JsonNode file = streamOk("video.bin", content);

        assertThat(file.get("sizeBytes").asLong()).isEqualTo(content.length);
        assertThat(file.get("sha256").asText()).isEqualTo(sha256(content));
        assertThat(file.get("etag").asText()).endsWith("-3\"");
        assertThat(get("/files/" + file.get("id").asText() + "/content").body()).isEqualTo(content);
        assertThat(storage.listMultipartUploads()).isEmpty();
    }

    @Test
    void exactMultipleOfThePartSizeHasNoEmptyTrailingPart() {
        byte[] content = randomBytes(10 * MB, 8);
        JsonNode file = streamOk("exact.bin", content);
        assertThat(file.get("etag").asText()).endsWith("-2\"");
        assertThat(get("/files/" + file.get("id").asText() + "/content").body()).isEqualTo(content);
    }

    /** Checked before CompleteMultipartUpload: the corrupted object never becomes visible. */
    @Test
    void checksumMismatchAbortsBeforeTheObjectExists() {
        byte[] content = randomBytes(11 * MB, 9);
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(url("/files/stream?name=x.bin"))
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-SHA256", sha256(new byte[] {1}))
                .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                .build());

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(read(response).get("detail").asText()).isEqualTo("content does not match the declared SHA-256");
        assertThat(storage.listMultipartUploads()).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from stored_file where original_name = 'x.bin'", Long.class))
                .isZero();
    }

    @Test
    void matchingChecksumIsAccepted() {
        byte[] content = randomBytes(MB, 10);
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(url("/files/stream?name=ok.bin"))
                .header("Content-Type", "application/octet-stream")
                .header("X-Content-SHA256", sha256(content).toUpperCase())
                .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                .build());
        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void sizeLimitIsEnforcedWhileStreamingAndTheUploadIsAborted() {
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return len;
            }
        };
        assertThatThrownBy(() -> uploader.upload(endless, "files/limit-test", "application/octet-stream",
                12L * MB, null))
                .isInstanceOf(PayloadTooLargeException.class);
        assertThat(storage.listMultipartUploads()).isEmpty();
        assertThat(storage.head("files/limit-test")).isEmpty();
    }

    /** What Tomcat does when the client goes away mid-upload: the next read throws. */
    @Test
    void clientDisconnectingMidUploadLeavesNoPartsBehind() {
        InputStream dropsAfter7Mb = new InputStream() {
            private final InputStream data = new ByteArrayInputStream(randomBytes(7 * MB, 11));

            @Override
            public int read() throws IOException {
                return read(new byte[1], 0, 1);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = data.read(b, off, len);
                if (n < 0) {
                    throw new IOException("Connection reset by peer");
                }
                return n;
            }
        };
        assertThatThrownBy(() -> uploader.upload(dropsAfter7Mb, "files/disconnect-test", "application/octet-stream",
                32L * MB, null))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(storage.listMultipartUploads()).isEmpty();
        assertThat(storage.head("files/disconnect-test")).isEmpty();
    }

    @Test
    void sequentialAndParallelPartsProduceTheSameObject() {
        byte[] content = randomBytes(23 * MB, 13);
        for (int parallel : new int[] {1, 4}) {
            String key = "files/parallel-" + parallel;
            StreamingUploader.Result result = new StreamingUploader(storage, withParallelParts(parallel))
                    .upload(new ByteArrayInputStream(content), key, "application/octet-stream", 32L * MB, null);
            assertThat(result.parts()).isEqualTo(5);
            assertThat(result.sha256()).isEqualTo(sha256(content));
            try (var object = storage.get(key, null)) {
                assertThat(object.readAllBytes()).isEqualTo(content);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** A part failing while others are in flight: they finish, then the abort, so nothing stays behind. */
    @Test
    void failedPartAbortsAfterThePartsInFlightLand() {
        ObjectStorage failingThirdPart = new ObjectStorage(s3, presigner, props) {
            @Override
            public CompletedPart uploadPart(String key, String uploadId, int partNumber, InputStream body, long length) {
                if (partNumber == 3) {
                    throw new IllegalStateException("storage hiccup");
                }
                return super.uploadPart(key, uploadId, partNumber, body, length);
            }
        };
        StreamingUploader failing = new StreamingUploader(failingThirdPart, withParallelParts(4));
        assertThatThrownBy(() -> failing.upload(new ByteArrayInputStream(randomBytes(30 * MB, 14)),
                "files/failing-part", "application/octet-stream", 32L * MB, null))
                .hasMessage("storage hiccup");
        assertThat(storage.listMultipartUploads()).isEmpty();
        assertThat(storage.head("files/failing-part")).isEmpty();
    }

    @Test
    void pathInTheFileNameIsDroppedAndNeverReachesTheKey() {
        JsonNode file = streamOk("../../etc/passwd", "root".getBytes(StandardCharsets.UTF_8));
        assertThat(file.get("fileName").asText()).isEqualTo("passwd");
        assertThat(objectKey(file.get("id").asText()))
                .matches("files/\\d{4}/\\d{2}/\\d{2}/" + file.get("id").asText());
    }

    @Test
    void formUploadStoresTheSameWay() {
        byte[] content = randomBytes(6 * MB, 12);
        String boundary = "----files-test-boundary";
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"scan.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + content.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(content, 0, body, head.length, content.length);
        System.arraycopy(tail, 0, body, head.length + content.length, tail.length);

        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(url("/files/form"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build());

        assertThat(response.statusCode()).as(new String(response.body())).isEqualTo(201);
        JsonNode file = read(response);
        assertThat(file.get("uploadMode").asText()).isEqualTo("FORM");
        assertThat(file.get("contentType").asText()).isEqualTo("application/pdf");
        assertThat(file.get("sha256").asText()).isEqualTo(sha256(content));
    }

    @Test
    void invalidContentTypeHeaderIsRejected() {
        HttpResponse<byte[]> response = stream("a.txt", "text", new byte[] {1});
        assertThat(response.statusCode()).isEqualTo(400);
    }
}
