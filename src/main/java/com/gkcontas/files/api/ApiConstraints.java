package com.gkcontas.files.api;

final class ApiConstraints {

    /** type/subtype, no parameters: the signed Content-Type must match byte for byte. */
    static final String CONTENT_TYPE = "[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]*/[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]*";
    static final String SHA256 = "[0-9a-fA-F]{64}";
    static final int DEFAULT_RETENTION_DAYS = 30;

    private ApiConstraints() {
    }
}
