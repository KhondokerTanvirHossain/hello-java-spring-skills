package com.elioo.audit.tenant;

import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** A bucket and prefix ({@code s3://bucket/prefix}). A put names {@code If-None-Match: *}, so an object is never replaced. */
final class S3ExportDestination implements ExportDestination {

    private static final int PRECONDITION_FAILED = 412;
    /** An S3 bucket name: 3 to 63 lower-case letters, digits, dots and hyphens, a letter or digit at each end. */
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");

    private final S3Client client;
    private final String bucket;
    private final String prefix;

    S3ExportDestination(S3Client client, String bucket, String prefix) {
        this.client = Objects.requireNonNull(client, "client");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        String trimmed = prefix == null ? "" : prefix.replaceAll("^/+", "");
        this.prefix = trimmed.isEmpty() || trimmed.endsWith("/") ? trimmed : trimmed + "/";
    }

    static boolean validBucket(String name) {
        return BUCKET.matcher(name).matches();
    }

    @Override
    public String put(String key, Path file) {
        try {
            client.putObject(request -> request.bucket(bucket).key(prefix + key).contentType("application/zip")
                    .ifNoneMatch("*"), RequestBody.fromFile(file));
        } catch (S3Exception e) {
            if (e.statusCode() == PRECONDITION_FAILED) {
                throw new ExportExistsException(key);
            }
            throw e;
        }
        return "s3://" + bucket + "/" + prefix + key;
    }

    @Override
    public void close() {
        client.close();
    }
}
