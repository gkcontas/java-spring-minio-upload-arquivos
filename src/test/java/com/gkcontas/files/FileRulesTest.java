package com.gkcontas.files;

import static org.assertj.core.api.Assertions.assertThat;

import com.gkcontas.files.domain.StoredFile;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class FileRulesTest {

    @Test
    void objectKeyIsDatePrefixedAndHasNothingFromTheUser() {
        UUID id = UUID.fromString("7f1c2a44-0000-4000-8000-000000000001");
        assertThat(StoredFile.objectKeyFor(id, Instant.parse("2026-11-28T23:59:59Z")))
                .isEqualTo("files/2026/11/28/7f1c2a44-0000-4000-8000-000000000001");
    }
}
