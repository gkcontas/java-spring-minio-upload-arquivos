package com.gkcontas.files;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.gkcontas.files.storage.ObjectStorage.PresignedUpload;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PresignedUploadIT extends IntegrationTestBase {

    /** Computed by the HTTP client itself; it refuses to have them set by hand. */
    private static final Set<String> RESTRICTED = Set.of("host", "content-length");

    private JsonNode initiate(String name, String type, long size) {
        HttpResponse<byte[]> response = postJson("/files/uploads",
                Map.of("fileName", name, "contentType", type, "sizeBytes", size, "retentionDays", 7));
        assertThat(response.statusCode()).as(new String(response.body())).isEqualTo(201);
        return read(response);
    }

    /** Sends the PUT the way a browser would: straight to the storage, with the headers it was given. */
    private HttpResponse<byte[]> putToStorage(JsonNode upload, byte[] body, Map<String, String> overrides) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(upload.get("uploadUrl").asText()))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        for (Map.Entry<String, JsonNode> header : upload.get("headers").properties()) {
            if (!RESTRICTED.contains(header.getKey().toLowerCase())) {
                request.header(header.getKey(), overrides.getOrDefault(header.getKey().toLowerCase(), header.getValue().asText()));
            }
        }
        return send(request.build());
    }

    @Test
    void clientUploadsStraightToStorageAndTheApplicationVerifiesIt() {
        byte[] content = randomBytes(300_000, 1);
        JsonNode upload = initiate("report.pdf", "application/pdf", content.length);
        assertThat(upload.get("method").asText()).isEqualTo("PUT");
        assertThat(upload.get("headers").fieldNames()).toIterable()
                .contains("content-type", "if-none-match", "content-length");
        String id = upload.get("fileId").asText();

        assertThat(read(get("/files/" + id)).get("status").asText()).isEqualTo("PENDING");
        assertThat(putToStorage(upload, content, Map.of()).statusCode()).isEqualTo(200);

        HttpResponse<byte[]> completed = post("/files/" + id + "/complete");
        assertThat(completed.statusCode()).isEqualTo(200);
        JsonNode file = read(completed);
        assertThat(file.get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(file.get("sizeBytes").asLong()).isEqualTo(content.length);
        assertThat(file.get("uploadMode").asText()).isEqualTo("PRESIGNED");

        // complete is idempotent: a client retrying after a timeout gets the same answer
        assertThat(post("/files/" + id + "/complete").statusCode()).isEqualTo(200);
        assertThat(get("/files/" + id + "/content").body()).isEqualTo(content);
    }

    @Test
    void storageRejectsAContentTypeOtherThanTheSignedOne() {
        JsonNode upload = initiate("photo.png", "image/png", 10);
        HttpResponse<byte[]> response = putToStorage(upload, new byte[10], Map.of("content-type", "text/html"));
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(new String(response.body())).contains("SignatureDoesNotMatch");
    }

    @Test
    void storageRejectsALengthOtherThanTheSignedOne() {
        JsonNode upload = initiate("photo.png", "image/png", 10);
        HttpResponse<byte[]> response = putToStorage(upload, new byte[11], Map.of());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(storage.head(objectKey(upload.get("fileId").asText()))).isEmpty();
    }

    @Test
    void theSameUrlCannotOverwriteTheObjectOnceItExists() {
        byte[] content = randomBytes(1_000, 2);
        JsonNode upload = initiate("contract.pdf", "application/pdf", content.length);
        assertThat(putToStorage(upload, content, Map.of()).statusCode()).isEqualTo(200);
        assertThat(post("/files/" + upload.get("fileId").asText() + "/complete").statusCode()).isEqualTo(200);

        byte[] tampered = randomBytes(1_000, 3);
        assertThat(putToStorage(upload, tampered, Map.of()).statusCode()).isEqualTo(412);
        assertThat(get("/files/" + upload.get("fileId").asText() + "/content").body()).isEqualTo(content);
    }

    @Test
    void expiredUrlIsRejectedByTheStorage() throws InterruptedException {
        PresignedUpload upload = storage.presignPut("files/expiry-test", "text/plain", 2, Duration.ofSeconds(1));
        Thread.sleep(2_000);
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(URI.create(upload.url().toString()))
                .header("Content-Type", "text/plain")
                .header("If-None-Match", "*")
                .PUT(HttpRequest.BodyPublishers.ofString("hi"))
                .build());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(new String(response.body())).contains("expired");
    }

    @Test
    void hostIsPartOfTheSignatureSoTheUrlCannotBeRepointed() {
        JsonNode upload = initiate("a.txt", "text/plain", 2);
        String url = upload.get("uploadUrl").asText();
        assertThat(URI.create(url).getHost()).isEqualTo(MINIO.getHost());
        String other = MINIO.getHost().equals("localhost") ? "127.0.0.1" : "localhost";
        String repointed = url.replaceFirst("//" + MINIO.getHost() + ":", "//" + other + ":");
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(URI.create(repointed))
                .header("Content-Type", "text/plain")
                .header("If-None-Match", "*")
                .PUT(HttpRequest.BodyPublishers.ofString("hi"))
                .build());
        assertThat(response.statusCode()).isEqualTo(403);
    }

    @Test
    void completeBeforeTheUploadIsAConflict() {
        JsonNode upload = initiate("late.txt", "text/plain", 5);
        HttpResponse<byte[]> response = post("/files/" + upload.get("fileId").asText() + "/complete");
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(read(response).get("detail").asText()).isEqualTo("object has not been uploaded yet");
    }

    @Test
    void objectNotMatchingTheDeclarationIsRejectedOnComplete() {
        JsonNode upload = initiate("data.csv", "text/csv", 100);
        String id = upload.get("fileId").asText();
        // written behind the URL's back, as a misbehaving uploader with bucket access would
        storage.put(objectKey(id), "text/csv", new java.io.ByteArrayInputStream(new byte[50]), 50);

        HttpResponse<byte[]> response = post("/files/" + id + "/complete");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(read(get("/files/" + id)).get("status").asText()).isEqualTo("EXPIRED");
        assertThat(get("/files/" + id + "/content").statusCode()).isEqualTo(404);
    }

    @Test
    void declaredSizeAboveTheLimitIsRefusedBeforeSigning() {
        HttpResponse<byte[]> response = postJson("/files/uploads",
                Map.of("fileName", "big.iso", "contentType", "application/octet-stream", "sizeBytes", 17L * 1024 * 1024));
        assertThat(response.statusCode()).isEqualTo(413);
    }

    @Test
    void validationMessagesAreInEnglish() {
        HttpResponse<byte[]> response = postJson("/files/uploads",
                Map.of("fileName", "bad\nname.txt", "contentType", "not a type", "sizeBytes", 0, "retentionDays", 0));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(read(response).get("errors")).extracting(JsonNode::asText).containsExactly(
                "contentType: contentType must be a media type such as image/png",
                "fileName: fileName must not contain control characters",
                "retentionDays: retentionDays must be between 1 and 3650",
                "sizeBytes: sizeBytes must be positive");
    }
}
