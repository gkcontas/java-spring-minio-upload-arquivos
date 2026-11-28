CREATE TABLE stored_file (
    id                UUID PRIMARY KEY,
    object_key        VARCHAR(200) NOT NULL UNIQUE,
    original_name     VARCHAR(255) NOT NULL,
    content_type      VARCHAR(127) NOT NULL,
    declared_size     BIGINT,
    size_bytes        BIGINT,
    sha256            VARCHAR(64),
    etag              VARCHAR(80),
    status            VARCHAR(16)  NOT NULL,
    upload_mode       VARCHAR(16)  NOT NULL,
    retain_until      TIMESTAMPTZ  NOT NULL,
    legal_hold        BOOLEAN      NOT NULL DEFAULT FALSE,
    upload_deadline   TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL,
    completed_at      TIMESTAMPTZ,
    deleted_at        TIMESTAMPTZ,
    object_removed_at TIMESTAMPTZ,
    CONSTRAINT stored_file_status_ck
        CHECK (status IN ('PENDING', 'AVAILABLE', 'EXPIRED', 'DELETED')),
    CONSTRAINT stored_file_mode_ck
        CHECK (upload_mode IN ('PRESIGNED', 'STREAMED', 'FORM'))
);

-- Reconciler: pending uploads whose URL already expired.
CREATE INDEX stored_file_pending_deadline_idx
    ON stored_file (upload_deadline) WHERE status = 'PENDING';

-- Retention purge: files past their retention, and deleted files whose object
-- is still in the bucket.
CREATE INDEX stored_file_retention_idx
    ON stored_file (retain_until) WHERE status = 'AVAILABLE' AND NOT legal_hold;
CREATE INDEX stored_file_removal_idx
    ON stored_file (deleted_at) WHERE status IN ('DELETED', 'EXPIRED') AND object_removed_at IS NULL;
