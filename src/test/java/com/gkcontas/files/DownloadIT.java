package com.gkcontas.files;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class DownloadIT extends IntegrationTestBase {

    private static final String NAME = "relatório \"final\".pdf";

    private HttpResponse<byte[]> getWithRange(String path, String range) {
        return send(HttpRequest.newBuilder(url(path)).header("Range", range).GET().build());
    }

    @Test
    void proxyDownloadSendsTheOriginalNameSafelyEncoded() {
        byte[] content = randomBytes(2_000, 21);
        String id = streamOk(NAME, content).get("id").asText();

        HttpResponse<byte[]> response = get("/files/" + id + "/content");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(content);
        assertThat(response.headers().firstValue("Content-Length")).hasValue("2000");
        assertThat(response.headers().firstValue("Accept-Ranges")).hasValue("bytes");
        assertThat(response.headers().firstValue("Content-Disposition").orElseThrow())
                .startsWith("attachment;")
                .contains("filename*=UTF-8''relat%C3%B3rio%20%22final%22.pdf");
    }

    @Test
    void rangeIsPassedToTheStorage() {
        byte[] content = randomBytes(2_000, 22);
        String id = streamOk("clip.mp4", content).get("id").asText();

        HttpResponse<byte[]> response = getWithRange("/files/" + id + "/content", "bytes=100-199");
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(response.headers().firstValue("Content-Range")).hasValue("bytes 100-199/2000");
        assertThat(response.body()).isEqualTo(Arrays.copyOfRange(content, 100, 200));

        HttpResponse<byte[]> tail = getWithRange("/files/" + id + "/content", "bytes=-10");
        assertThat(tail.body()).isEqualTo(Arrays.copyOfRange(content, 1990, 2000));
    }

    @Test
    void rangeBeyondTheEndIsNotSatisfiable() {
        String id = streamOk("small.bin", new byte[10]).get("id").asText();
        assertThat(getWithRange("/files/" + id + "/content", "bytes=50-60").statusCode()).isEqualTo(416);
        assertThat(getWithRange("/files/" + id + "/content", "bytes=1-2,5-6").statusCode()).isEqualTo(400);
    }

    @Test
    void redirectDownloadIsServedByTheStorageWithTheSameName() {
        byte[] content = randomBytes(5_000, 23);
        String id = streamOk(NAME, content).get("id").asText();

        HttpResponse<byte[]> redirect = get("/files/" + id + "/download");
        assertThat(redirect.statusCode()).isEqualTo(302);
        URI location = URI.create(redirect.headers().firstValue("Location").orElseThrow());
        assertThat(location.toString()).startsWith(minioEndpoint()).contains("X-Amz-Signature=");

        HttpResponse<byte[]> fromStorage = send(HttpRequest.newBuilder(location).GET().build());
        assertThat(fromStorage.statusCode()).isEqualTo(200);
        assertThat(fromStorage.body()).isEqualTo(content);
        assertThat(fromStorage.headers().firstValue("Content-Disposition").orElseThrow())
                .contains("filename*=UTF-8''relat%C3%B3rio%20%22final%22.pdf");
    }

    @Test
    void unknownOrPendingFilesAreNotDownloadable() {
        assertThat(get("/files/00000000-0000-0000-0000-000000000000/content").statusCode()).isEqualTo(404);
        JsonNode pending = read(postJson("/files/uploads", java.util.Map.of(
                "fileName", "p.txt", "contentType", "text/plain", "sizeBytes", 3)));
        assertThat(get("/files/" + pending.get("fileId").asText() + "/download").statusCode()).isEqualTo(404);
        assertThat(get("/files/not-a-uuid").statusCode()).isEqualTo(400);
    }
}
