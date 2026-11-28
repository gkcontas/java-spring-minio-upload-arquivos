package com.gkcontas.files.storage;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;

/**
 * Creates the bucket on startup so the project runs with one compose command.
 * In production the bucket, its lifecycle rules and its policies belong to
 * infrastructure as code, and the application's credentials should not be
 * allowed to create buckets at all.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class BucketInitializer implements ApplicationRunner {

    private final S3Client s3;
    private final StorageProperties props;

    @Override
    public void run(ApplicationArguments args) {
        try {
            s3.headBucket(b -> b.bucket(props.bucket()));
        } catch (NoSuchBucketException e) {
            s3.createBucket(b -> b.bucket(props.bucket()));
            log.info("created bucket {}", props.bucket());
        }
    }
}
