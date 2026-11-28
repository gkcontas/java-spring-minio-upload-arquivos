package com.gkcontas.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gkcontas.files.storage.ObjectStorage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Random;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;

/**
 * Singleton containers, started once per JVM in a static initializer. Never
 * {@code @Testcontainers}: cached Spring contexts would outlive a per-class container.
 *
 * <p>The official {@code minio/minio} image is no longer published on Docker Hub;
 * the Bitnami build of the same server has a fixed tag. The Testcontainers MinIO
 * module only accepts the official image name, hence the generic container.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class IntegrationTestBase {

    protected static final String MINIO_USER = "files-admin";
    protected static final String MINIO_PASSWORD = "files-secret";

    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("files")
                    .withUsername("files")
                    .withPassword("files");

    protected static final GenericContainer<?> MINIO =
            new GenericContainer<>("bitnamilegacy/minio:2025.7.23-debian-12-r5")
                    .withEnv("MINIO_ROOT_USER", MINIO_USER)
                    .withEnv("MINIO_ROOT_PASSWORD", MINIO_PASSWORD)
                    .withExposedPorts(9000)
                    // The image starts MinIO once in the background to configure it, stops
                    // it and starts it again: the health endpoint answers during the first
                    // run. Waiting for the end of the setup first, then for health.
                    .waitingFor(new WaitAllStrategy()
                            .withStrategy(Wait.forLogMessage(".*MinIO setup finished.*", 1))
                            .withStrategy(Wait.forHttp("/minio/health/live").forPort(9000))
                            .withStartupTimeout(Duration.ofSeconds(60)));

    static {
        POSTGRES.start();
        MINIO.start();
    }

    protected static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @LocalServerPort
    protected int port;

    @Autowired
    protected ObjectMapper json;

    @Autowired
    protected ObjectStorage storage;

    @Autowired
    protected JdbcTemplate jdbc;

    protected static String minioEndpoint() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("files.storage.endpoint", IntegrationTestBase::minioEndpoint);
        registry.add("files.storage.public-endpoint", IntegrationTestBase::minioEndpoint);
        registry.add("files.storage.access-key", () -> MINIO_USER);
        registry.add("files.storage.secret-key", () -> MINIO_PASSWORD);
    }

    protected URI url(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    protected static HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    protected HttpResponse<byte[]> postJson(String path, Object body) {
        try {
            return send(HttpRequest.newBuilder(url(path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    protected HttpResponse<byte[]> post(String path) {
        return send(HttpRequest.newBuilder(url(path)).POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    protected HttpResponse<byte[]> get(String path) {
        return send(HttpRequest.newBuilder(url(path)).GET().build());
    }

    /** Streams bytes through the application. */
    protected HttpResponse<byte[]> stream(String name, String contentType, byte[] content) {
        return send(HttpRequest.newBuilder(url("/files/stream?name=" + encode(name)))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content))
                .build());
    }

    protected JsonNode streamOk(String name, byte[] content) {
        HttpResponse<byte[]> response = stream(name, "application/octet-stream", content);
        if (response.statusCode() != 201) {
            throw new AssertionError("stream upload failed: " + response.statusCode() + " " + new String(response.body()));
        }
        return read(response);
    }

    protected JsonNode read(HttpResponse<byte[]> response) {
        try {
            return json.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    protected static String encode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    protected static byte[] randomBytes(int size, long seed) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    protected static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    protected String objectKey(String fileId) {
        return jdbc.queryForObject("select object_key from stored_file where id = ?::uuid", String.class, fileId);
    }
}
