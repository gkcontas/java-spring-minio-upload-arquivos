package com.gkcontas.files.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record InitiateUploadRequest(
        @NotBlank(message = "fileName is required")
        @Size(max = 255, message = "fileName must have at most 255 characters")
        @Pattern(regexp = "[^\\p{Cntrl}]*", message = "fileName must not contain control characters")
        String fileName,

        @NotBlank(message = "contentType is required")
        @Pattern(regexp = ApiConstraints.CONTENT_TYPE, message = "contentType must be a media type such as image/png")
        String contentType,

        @NotNull(message = "sizeBytes is required")
        @Positive(message = "sizeBytes must be positive")
        Long sizeBytes,

        @Min(value = 1, message = "retentionDays must be between 1 and 3650")
        @Max(value = 3650, message = "retentionDays must be between 1 and 3650")
        Integer retentionDays) {

    public int retentionDaysOrDefault() {
        return retentionDays == null ? ApiConstraints.DEFAULT_RETENTION_DAYS : retentionDays;
    }
}
