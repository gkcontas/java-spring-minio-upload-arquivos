package com.gkcontas.files.domain;

public enum FileStatus {
    /** Row exists, the object may or may not have arrived yet (presigned flow). */
    PENDING,
    /** Object verified against the declared metadata; downloadable. */
    AVAILABLE,
    /** Upload never arrived, or arrived not matching what was declared. */
    EXPIRED,
    /** Deleted by the user or by the retention policy. */
    DELETED
}
