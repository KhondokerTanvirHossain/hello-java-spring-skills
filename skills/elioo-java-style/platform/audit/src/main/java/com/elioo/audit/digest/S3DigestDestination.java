package com.elioo.audit.digest;

import java.time.Clock;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectLockMode;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Digests as objects in an object-locked bucket ({@code s3://bucket/prefix}). Each is put with retention
 * mode {@code COMPLIANCE} until now + {@code elioo.audit.retention}: until then nobody, the bucket's owner
 * and the root account included, can delete it or shorten its retention. A put names
 * {@code If-None-Match: *}, so a digest is never replaced by a newer version under its name either.
 *
 * <p>The bucket is the operator's: made with object lock on (which also turns versioning on). A bucket
 * without it refuses the put, and the digest job fails loudly.
 */
public final class S3DigestDestination implements DigestDestination, AutoCloseable {

    private static final int PRECONDITION_FAILED = 412;

    private final S3Client client;
    private final String bucket;
    private final String prefix;
    private final Period retention;
    private final Clock clock;

    /**
     * @param prefix the key prefix the digests sit under: {@code a/b}, {@code a/b/} and {@code /a/b} are the
     *               same; empty is the bucket's root
     */
    public S3DigestDestination(S3Client client, String bucket, String prefix, Period retention, Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        this.retention = Objects.requireNonNull(retention, "retention");
        this.clock = Objects.requireNonNull(clock, "clock");
        String trimmed = prefix == null ? "" : prefix.replaceAll("^/+", "");
        this.prefix = trimmed.isEmpty() || trimmed.endsWith("/") ? trimmed : trimmed + "/";
    }

    public String bucket() {
        return bucket;
    }

    public String prefix() {
        return prefix;
    }

    @Override
    public void write(HeadDigest digest) {
        Instant retainUntil = Instant.now(clock).atZone(ZoneOffset.UTC).plus(retention).toInstant();
        try {
            client.putObject(request -> request.bucket(bucket)
                            .key(prefix + digest.name())
                            .contentType("application/json")
                            .ifNoneMatch("*")
                            .objectLockMode(ObjectLockMode.COMPLIANCE)
                            .objectLockRetainUntilDate(retainUntil),
                    RequestBody.fromBytes(digest.toJson()));
        } catch (S3Exception e) {
            if (e.statusCode() == PRECONDITION_FAILED) {
                throw new IllegalStateException("digest " + digest.name() + " is already written", e);
            }
            throw e;
        }
    }

    @Override
    public List<HeadDigest> readAll() {
        return names().sorted()
                .map(name -> read(name).map(HeadDigest::fromJson).orElseThrow(
                        () -> new IllegalStateException("digest " + name + " disappeared while being read")))
                .toList();
    }

    @Override
    public Optional<byte[]> read(String name) {
        if (!HeadDigest.isName(name)) {
            return Optional.empty();
        }
        try {
            return Optional.of(client.getObjectAsBytes(request -> request.bucket(bucket).key(prefix + name))
                    .asByteArray());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<String> latestNames(int n) {
        return names().sorted(Comparator.reverseOrder()).limit(n).toList();
    }

    /** The digest names directly under the prefix; deeper keys and other objects are not digests. */
    private Stream<String> names() {
        return client.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix + "audit-heads-"))
                .contents().stream()
                .map(S3Object::key)
                .map(key -> key.substring(prefix.length()))
                .filter(HeadDigest::isName);
    }

    @Override
    public void close() {
        client.close();
    }
}
