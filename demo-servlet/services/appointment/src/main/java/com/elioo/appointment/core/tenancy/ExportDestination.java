package com.elioo.appointment.core.tenancy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Where a tenant export goes (P51, R21; plan 2 R5): {@code file:/dir} or {@code s3://bucket/prefix}
 * ({@code elioo.export.destination}, {@code ELIOO_EXPORT_DESTINATION}; the run mode's {@code --elioo.export.out}), each
 * export under the key {@link #key} {@code <slug>/<commandId>/<service>-<context>.zip}. A key that exists is never
 * overwritten: {@link #write} refuses it with {@code IllegalStateException("exists")}.
 *
 * <p>An {@code s3://} destination is put with {@code If-None-Match: *}. Its client is made on the first write: endpoint
 * {@code elioo.export.s3-endpoint} and region {@code elioo.export.s3-region} (the SDK's own defaults when empty),
 * credentials from the AWS default chain (environment, web identity, instance or task role), never a setting of the
 * service, as the audit service's digest destination does. One put carries the zip, so an export is at most 5 GB.
 */
public final class ExportDestination implements AutoCloseable {

    /** The settings a destination comes from, named in every refusal. */
    static final String SETTING = "elioo.export.destination (ELIOO_EXPORT_DESTINATION) or --elioo.export.out";

    /** An S3 bucket name: 3 to 63 lower-case letters, digits, dots and hyphens, a letter or digit at each end. */
    private static final Pattern BUCKET = Pattern.compile("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,62}");
    private static final int PRECONDITION_FAILED = 412;

    private final Path directory;
    private final String bucket;
    private final String prefix;
    private final String s3Endpoint;
    private final String s3Region;
    private S3Client s3;

    /** A destination with no setting: a watch answers each export command failed with this exception's class. */
    public static final class MissingDestinationException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        public MissingDestinationException() {
            super("No export destination is set: " + SETTING);
        }
    }

    private ExportDestination(Path directory, String bucket, String prefix, String s3Endpoint, String s3Region) {
        this.directory = directory;
        this.bucket = bucket;
        this.prefix = prefix;
        this.s3Endpoint = s3Endpoint;
        this.s3Region = s3Region;
    }

    /** {@code file:/dir} or {@code s3://bucket/prefix}, an {@code s3://} one with the SDK's own endpoint and region. */
    public static ExportDestination parse(String value) {
        return parse(value, null, null);
    }

    /**
     * {@code file:/dir} (an absolute directory, made on the first write) or {@code s3://bucket/prefix} (the prefix may be
     * empty).
     *
     * @param s3Endpoint an S3-compatible store's endpoint, addressed by path ({@code elioo.export.s3-endpoint}); null or
     *                   empty for AWS's own
     * @param s3Region   the region ({@code elioo.export.s3-region}); null or empty for the SDK's own lookup
     * @throws IllegalArgumentException the value is of neither form; the message names the setting, never the value
     */
    public static ExportDestination parse(String value, String s3Endpoint, String s3Region) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(SETTING + " is empty: set file:/dir or s3://bucket/prefix");
        }
        if (value.startsWith("s3://")) {
            String location = value.substring("s3://".length());
            int slash = location.indexOf('/');
            String bucket = slash < 0 ? location : location.substring(0, slash);
            if (!BUCKET.matcher(bucket).matches()) {
                throw new IllegalArgumentException(SETTING + " names no valid bucket: s3://bucket/prefix, the bucket in"
                        + " lower case");
            }
            String trimmed = slash < 0 ? "" : location.substring(slash + 1).replaceAll("^/+", "");
            String prefix = trimmed.isEmpty() || trimmed.endsWith("/") ? trimmed : trimmed + "/";
            return new ExportDestination(null, bucket, prefix, blankToNull(s3Endpoint), blankToNull(s3Region));
        }
        if (value.startsWith("file:")) {
            return new ExportDestination(directory(value), null, null, null, null);
        }
        throw new IllegalArgumentException(SETTING + " is neither file:/dir nor s3://bucket/prefix");
    }

    /**
     * The key of one export: {@code <slug>/<commandId>/<service>-<context>.zip}.
     *
     * @throws IllegalArgumentException the slug, the service or the context is not of its form
     */
    public static String key(String tenantId, UUID commandId, String service, String context) {
        TenantNames.schema(tenantId);   // refuses a slug outside its form, so nothing else reaches the key
        Objects.requireNonNull(commandId, "commandId");
        if (service == null || !NAME.matcher(service).matches() || context == null || !NAME.matcher(context).matches()) {
            throw new IllegalArgumentException("A service and a context are [a-z][a-z0-9_-]{0,62}");
        }
        return tenantId + "/" + commandId + "/" + service + "-" + context + ".zip";
    }

    /** Where {@code key} is, or would be: {@code file:/dir/<key>} or {@code s3://bucket/prefix/<key>}. */
    public String location(String key) {
        return directory != null ? "file:" + directory.resolve(key) : "s3://" + bucket + "/" + prefix + key;
    }

    /**
     * Writes the zip under {@code key}, never over an object that is there: a file is copied beside its target and then
     * moved to it, so the target is whole or absent; an S3 object is put with {@code If-None-Match: *}.
     *
     * @return the object's location ({@link #location})
     * @throws IllegalStateException {@code "exists"}: the key is taken, and kept as it was
     */
    public String write(String key, Path zip) {
        return directory != null ? writeFile(key, zip) : writeObject(key, zip);
    }

    private String writeFile(String key, Path zip) {
        Path target = directory.resolve(key).normalize();
        if (!target.startsWith(directory)) {
            throw new IllegalArgumentException("The key leaves the export directory");
        }
        Path part = null;
        try {
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                throw new IllegalStateException("exists");
            }
            part = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".part");
            Files.copy(zip, part, StandardCopyOption.REPLACE_EXISTING);
            // Without REPLACE_EXISTING a move refuses a target that is there.
            Files.move(part, target);
            return location(key);
        } catch (FileAlreadyExistsException e) {
            throw new IllegalStateException("exists", e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deleteQuietly(part);
        }
    }

    private String writeObject(String key, Path zip) {
        try {
            client().putObject(request -> request.bucket(bucket).key(prefix + key).contentType("application/zip")
                    .ifNoneMatch("*"), RequestBody.fromFile(zip));
            return location(key);
        } catch (S3Exception e) {
            if (e.statusCode() == PRECONDITION_FAILED) {
                throw new IllegalStateException("exists", e);
            }
            throw e;
        }
    }

    private synchronized S3Client client() {
        if (s3 == null) {
            S3ClientBuilder builder = S3Client.builder().credentialsProvider(DefaultCredentialsProvider.builder().build());
            if (s3Endpoint != null) {
                // An endpoint of its own (MinIO, another S3-compatible store) addresses buckets by path.
                builder.endpointOverride(URI.create(s3Endpoint)).forcePathStyle(true);
            }
            if (s3Region != null) {
                builder.region(Region.of(s3Region));
            }
            s3 = builder.build();
        }
        return s3;
    }

    /** Closes the S3 client, when one was made. */
    @Override
    public synchronized void close() {
        if (s3 != null) {
            s3.close();
            s3 = null;
        }
    }

    private static Path directory(String value) {
        try {
            URI uri = new URI(value);
            if (uri.isOpaque()) {
                throw new IllegalArgumentException(SETTING + " is not an absolute file:/dir");
            }
            return Path.of(uri).toAbsolutePath().normalize();
        } catch (URISyntaxException | IllegalArgumentException | FileSystemNotFoundException e) {
            throw new IllegalArgumentException(SETTING + " is not an absolute file:/dir", e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // A part file left behind is named as one and never read.
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
