package com.gkcontas.files.domain;

/** The bytes arrived but do not match what was declared (size, type, checksum). */
public class UploadRejectedException extends RuntimeException {

    public UploadRejectedException(String message) {
        super(message);
    }
}
