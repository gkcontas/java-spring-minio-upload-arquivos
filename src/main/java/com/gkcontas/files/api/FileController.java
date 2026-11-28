package com.gkcontas.files.api;

import com.gkcontas.files.domain.FileService;
import com.gkcontas.files.domain.FileService.InitiatedUpload;
import com.gkcontas.files.domain.StoredFile;
import com.gkcontas.files.domain.UploadMode;
import com.gkcontas.files.storage.ObjectStorage;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

@Validated
@RestController
@RequestMapping("/files")
@RequiredArgsConstructor
class FileController {

    private static final String DEFAULT_TYPE = MediaType.APPLICATION_OCTET_STREAM_VALUE;

    private final FileService service;
    private final ObjectStorage storage;

    /** Step 1 of the presigned flow: the bytes go from the client straight to the storage. */
    @PostMapping("/uploads")
    ResponseEntity<InitiateUploadResponse> initiate(@Valid @RequestBody InitiateUploadRequest request) {
        InitiatedUpload initiated = service.initiateUpload(request.fileName(), request.contentType(),
                request.sizeBytes(), request.retentionDaysOrDefault());
        Map<String, String> headers = new LinkedHashMap<>();
        initiated.upload().requiredHeaders().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("host")) {
                headers.put(name, String.join(",", values));
            }
        });
        InitiateUploadResponse body = new InitiateUploadResponse(initiated.file().getId(),
                initiated.upload().url().toString(), initiated.upload().method(), headers,
                initiated.upload().expiresAt());
        return ResponseEntity.created(URI.create("/files/" + initiated.file().getId())).body(body);
    }

    /** Step 2: the application checks the object before it becomes downloadable. */
    @PostMapping("/{id}/complete")
    FileResponse complete(@PathVariable UUID id) {
        return FileResponse.from(service.complete(id));
    }

    /**
     * Raw body, read straight from the socket and streamed to the storage in
     * parts: nothing on disk, one part in memory.
     */
    @PostMapping("/stream")
    ResponseEntity<FileResponse> stream(
            InputStream body,
            @RequestParam("name") @NotBlank(message = "name is required")
            @Size(max = 255, message = "name must have at most 255 characters")
            @Pattern(regexp = "[^\\p{Cntrl}]*", message = "name must not contain control characters") String name,
            @RequestParam(name = "retentionDays", defaultValue = "30")
            @Min(value = 1, message = "retentionDays must be between 1 and 3650")
            @Max(value = 3650, message = "retentionDays must be between 1 and 3650") int retentionDays,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, defaultValue = DEFAULT_TYPE)
            @Pattern(regexp = ApiConstraints.CONTENT_TYPE, message = "Content-Type must be a media type such as image/png")
            String contentType,
            @RequestHeader(name = "X-Content-SHA256", required = false)
            @Pattern(regexp = ApiConstraints.SHA256, message = "X-Content-SHA256 must be 64 hex characters")
            String sha256) {
        StoredFile file = service.store(body, name, contentType, retentionDays, sha256, UploadMode.STREAMED);
        return created(file);
    }

    /**
     * multipart/form-data, for comparison: Tomcat writes the whole file to its
     * temp directory before this method runs, and only then the upload to the
     * storage starts.
     */
    @PostMapping(path = "/form", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<FileResponse> form(
            @RequestPart("file") MultipartFile file,
            @RequestParam(name = "retentionDays", defaultValue = "30")
            @Min(value = 1, message = "retentionDays must be between 1 and 3650")
            @Max(value = 3650, message = "retentionDays must be between 1 and 3650") int retentionDays)
            throws IOException {
        String name = file.getOriginalFilename() == null ? "file" : file.getOriginalFilename();
        String type = file.getContentType() == null ? DEFAULT_TYPE : file.getContentType();
        try (InputStream in = file.getInputStream()) {
            return created(service.store(in, name, type, retentionDays, null, UploadMode.FORM));
        }
    }

    @GetMapping("/{id}")
    FileResponse metadata(@PathVariable UUID id) {
        return FileResponse.from(service.find(id));
    }

    /**
     * Proxy download. The Range header goes to the storage as is, so a
     * resumed download or a video seek reads only what it needs (206).
     */
    @GetMapping("/{id}/content")
    ResponseEntity<StreamingResponseBody> content(
            @PathVariable UUID id,
            @RequestHeader(name = HttpHeaders.RANGE, required = false)
            @Pattern(regexp = "bytes=\\d*-\\d*", message = "only a single byte range is supported") String range) {
        StoredFile file = service.findAvailable(id);
        ResponseInputStream<GetObjectResponse> object = storage.get(file.getObjectKey(), range);
        GetObjectResponse meta = object.response();
        StreamingResponseBody body = out -> {
            try (object) {
                object.transferTo(out);
            }
        };
        ResponseEntity.BodyBuilder response = ResponseEntity
                .status(meta.contentRange() != null ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK)
                .contentType(MediaType.parseMediaType(file.getContentType()))
                .contentLength(meta.contentLength())
                .eTag(meta.eTag())
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_DISPOSITION, FileService.contentDisposition(file));
        if (meta.contentRange() != null) {
            response.header(HttpHeaders.CONTENT_RANGE, meta.contentRange());
        }
        return response.body(body);
    }

    /** Redirect download: the storage serves the bytes, the application only signs. */
    @GetMapping("/{id}/download")
    ResponseEntity<Void> download(@PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(service.downloadUrl(id).toString()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@PathVariable UUID id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{id}/legal-hold")
    FileResponse legalHold(@PathVariable UUID id, @Valid @RequestBody LegalHoldRequest request) {
        return FileResponse.from(service.setLegalHold(id, request.enabled()));
    }

    private static ResponseEntity<FileResponse> created(StoredFile file) {
        return ResponseEntity.created(URI.create("/files/" + file.getId())).body(FileResponse.from(file));
    }
}
