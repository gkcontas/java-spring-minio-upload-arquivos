package com.gkcontas.files.api;

import jakarta.validation.constraints.NotNull;

public record LegalHoldRequest(@NotNull(message = "enabled is required") Boolean enabled) {
}
