package com.gkcontas.files;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.gkcontas.files.domain.StoredFileRepository;
import com.gkcontas.files.maintenance.MaintenanceJobs;
import com.gkcontas.files.maintenance.MaintenanceJobs.PurgeResult;
import com.gkcontas.files.maintenance.MaintenanceProperties;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class MaintenanceIT extends IntegrationTestBase {

    @Autowired
    MaintenanceJobs jobs;

    @Autowired
    StoredFileRepository repository;

    @Autowired
    Clock clock;

    @BeforeEach
    void clean() {
        // previous classes leave DELETED rows behind; purge them so the counts here are our own
        jobs.purge();
        storage.listMultipartUploads().forEach(u -> storage.abortMultipart(u.key(), u.uploadId()));
    }

    private String status(String id) {
        return jdbc.queryForObject("select status from stored_file where id = ?::uuid", String.class, id);
    }

    private void pastDeadline(String id) {
        jdbc.update("update stored_file set upload_deadline = now() - interval '1 minute' where id = ?::uuid", id);
    }

    private void pastRetention(String id) {
        jdbc.update("update stored_file set retain_until = now() - interval '1 minute' where id = ?::uuid", id);
    }

    private JsonNode initiate(String name, long size) {
        return read(postJson("/files/uploads", Map.of("fileName", name, "contentType", "text/plain", "sizeBytes", size)));
    }

    private void putToStorage(JsonNode upload, byte[] body) {
        HttpResponse<byte[]> response = send(HttpRequest.newBuilder(URI.create(upload.get("uploadUrl").asText()))
                .header("Content-Type", "text/plain")
                .header("If-None-Match", "*")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                .build());
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void reconcilerDecidesByTheObjectNotByTheMissingCompleteCall() {
        // uploaded, then the client closed the tab before calling complete
        JsonNode uploaded = initiate("uploaded.txt", 4);
        putToStorage(uploaded, "data".getBytes());
        // never uploaded
        JsonNode abandoned = initiate("abandoned.txt", 4);
        // something else is at the key, not what was declared
        JsonNode wrong = initiate("wrong.txt", 4);
        String wrongKey = objectKey(wrong.get("fileId").asText());
        storage.put(wrongKey, "text/plain", new ByteArrayInputStream(new byte[9]), 9);
        // URL still valid: must not be touched
        JsonNode inFlight = initiate("in-flight.txt", 4);

        List.of(uploaded, abandoned, wrong).forEach(u -> pastDeadline(u.get("fileId").asText()));
        MaintenanceJobs.ReconcileResult result = jobs.reconcilePending();

        assertThat(result.available()).isEqualTo(1);
        assertThat(result.expired()).isEqualTo(2);
        assertThat(status(uploaded.get("fileId").asText())).isEqualTo("AVAILABLE");
        assertThat(status(abandoned.get("fileId").asText())).isEqualTo("EXPIRED");
        assertThat(status(wrong.get("fileId").asText())).isEqualTo("EXPIRED");
        assertThat(status(inFlight.get("fileId").asText())).isEqualTo("PENDING");

        // the mismatching object goes with the expired rows on the next purge
        assertThat(storage.head(wrongKey)).isPresent();
        jobs.purge();
        assertThat(storage.head(wrongKey)).isEmpty();

        // a late complete on an expired upload is a conflict, not a resurrection
        assertThat(post("/files/" + abandoned.get("fileId").asText() + "/complete").statusCode()).isEqualTo(409);
    }

    @Test
    void retentionPurgeSkipsFilesUnderLegalHold() {
        String expiring = streamOk("expiring.txt", "a".getBytes()).get("id").asText();
        String held = streamOk("held.txt", "b".getBytes()).get("id").asText();
        String kept = streamOk("kept.txt", "c".getBytes()).get("id").asText();
        HttpResponse<byte[]> hold = send(HttpRequest.newBuilder(url("/files/" + held + "/legal-hold"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":true}"))
                .build());
        assertThat(hold.statusCode()).isEqualTo(200);
        pastRetention(expiring);
        pastRetention(held);

        PurgeResult result = jobs.purge();

        assertThat(result.retentionExpired()).isEqualTo(1);
        assertThat(result.objectsRemoved()).isEqualTo(1);
        assertThat(status(expiring)).isEqualTo("DELETED");
        assertThat(storage.head(objectKey(expiring))).isEmpty();
        assertThat(status(held)).isEqualTo("AVAILABLE");
        assertThat(storage.head(objectKey(held))).isPresent();
        assertThat(status(kept)).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("select object_removed_at is not null from stored_file where id = ?::uuid",
                Boolean.class, expiring)).isTrue();
    }

    @Test
    void deleteIsSoftUntilThePurgeAndRefusedUnderLegalHold() {
        String id = streamOk("doc.txt", "x".getBytes()).get("id").asText();
        String key = objectKey(id);
        HttpResponse<byte[]> holdOn = send(HttpRequest.newBuilder(url("/files/" + id + "/legal-hold"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":true}")).build());
        assertThat(holdOn.statusCode()).isEqualTo(200);

        HttpResponse<byte[]> refused = send(HttpRequest.newBuilder(url("/files/" + id)).DELETE().build());
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(read(refused).get("detail").asText()).isEqualTo("file is under legal hold");

        send(HttpRequest.newBuilder(url("/files/" + id + "/legal-hold"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}")).build());
        assertThat(send(HttpRequest.newBuilder(url("/files/" + id)).DELETE().build()).statusCode()).isEqualTo(204);
        assertThat(send(HttpRequest.newBuilder(url("/files/" + id)).DELETE().build()).statusCode()).isEqualTo(204);

        assertThat(get("/files/" + id + "/content").statusCode()).isEqualTo(404);
        assertThat(storage.head(key)).as("object stays until the purge").isPresent();
        jobs.purge();
        assertThat(storage.head(key)).isEmpty();
        assertThat(read(get("/files/" + id)).get("status").asText()).isEqualTo("DELETED");
    }

    @Test
    void batchDeleteRemovesInOneCallWhatSingleDeletesTakeOneCallEach() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ids.add(streamOk("batch-" + i + ".txt", new byte[] {(byte) i}).get("id").asText());
        }
        ids.subList(0, 3).forEach(id -> send(HttpRequest.newBuilder(url("/files/" + id)).DELETE().build()));
        MaintenanceJobs single = new MaintenanceJobs(repository, storage,
                new MaintenanceProperties(false, 1, 500, Duration.ZERO, Duration.ZERO), clock);
        assertThat(single.purge().deleteCalls()).isEqualTo(3);

        ids.subList(3, 6).forEach(id -> send(HttpRequest.newBuilder(url("/files/" + id)).DELETE().build()));
        PurgeResult batch = jobs.purge();
        assertThat(batch.objectsRemoved()).isEqualTo(3);
        assertThat(batch.deleteCalls()).isEqualTo(1);
        ids.forEach(id -> assertThat(storage.head(objectKey(id))).isEmpty());
    }

    @Test
    void sweeperRemovesObjectsNoRowKnowsAbout() {
        String known = streamOk("known.txt", "k".getBytes()).get("id").asText();
        String orphanKey = "files/2020/01/01/00000000-0000-0000-0000-00000000dead";
        storage.put(orphanKey, "text/plain", new ByteArrayInputStream(new byte[3]), 3);

        MaintenanceJobs.SweepResult result = jobs.sweepOrphans();

        assertThat(result.orphansRemoved()).isGreaterThanOrEqualTo(1);
        assertThat(storage.head(orphanKey)).isEmpty();
        assertThat(storage.head(objectKey(known))).isPresent();
    }

    /** Parts of an abandoned upload are invisible to ListObjects but take space until aborted. */
    @Test
    void staleMultipartUploadsAreAbortedAndTheirBytesReported() {
        String key = "files/abandoned-multipart";
        String uploadId = storage.createMultipart(key, "application/octet-stream");
        byte[] part = randomBytes(5 * 1024 * 1024, 31);
        storage.uploadPart(key, uploadId, 1, new ByteArrayInputStream(part), part.length);
        assertThat(storage.head(key)).isEmpty();
        assertThat(storage.listMultipartUploads()).extracting(u -> u.uploadId()).contains(uploadId);

        HttpResponse<byte[]> response = post("/maintenance/abort-stale-multipart");

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode result = read(response);
        assertThat(result.get("aborted").asInt()).isEqualTo(1);
        assertThat(result.get("bytesReclaimed").asLong()).isEqualTo(part.length);
        assertThat(storage.listMultipartUploads()).isEmpty();
    }

    @Test
    void unknownJobIsNotFound() {
        assertThat(post("/maintenance/compact").statusCode()).isEqualTo(404);
    }
}
