package com.elioo.audit.tenant;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Path;
import java.util.function.Supplier;

import software.amazon.awssdk.services.s3.S3Client;

/**
 * Where a tenant's export goes (R5): {@code s3://bucket/prefix} or {@code file:/dir}, one for the whole system
 * ({@code elioo.audit.tenancy.export-destination}). The S3 client is the digests': the same endpoint, region and
 * credential chain. An object is never replaced.
 */
public interface ExportDestination extends AutoCloseable {

    /**
     * Stores {@code file} under {@code key}, which is {@code <slug>/<commandId>/audit-audit.zip}.
     *
     * @return where it is: a {@code file:} or {@code s3://} URI
     * @throws ExportExistsException an object is already under the key; nothing was written
     */
    String put(String key, Path file);

    @Override
    default void close() {
    }

    /** The destination {@code spec} names; one that refuses every export when {@code spec} is empty. */
    static ExportDestination of(String spec, Supplier<S3Client> s3) {
        if (spec == null || spec.isBlank()) {
            return (key, file) -> {
                throw new IllegalStateException("elioo.audit.tenancy.export-destination (AUDIT_TENANT_EXPORT_DESTINATION)"
                        + " is empty: the export has nowhere to go");
            };
        }
        if (spec.startsWith("s3://")) {
            String location = spec.substring("s3://".length());
            int slash = location.indexOf('/');
            String bucket = slash < 0 ? location : location.substring(0, slash);
            if (!S3ExportDestination.validBucket(bucket)) {
                throw new IllegalStateException("elioo.audit.tenancy.export-destination names no valid bucket:"
                        + " s3://bucket/prefix, the bucket in lower case");
            }
            return new S3ExportDestination(s3.get(), bucket, slash < 0 ? "" : location.substring(slash + 1));
        }
        if (spec.startsWith("file:")) {
            return new FileExportDestination(directory(spec));
        }
        throw new IllegalStateException("elioo.audit.tenancy.export-destination is neither s3://bucket/prefix nor file:/dir");
    }

    private static Path directory(String spec) {
        try {
            URI uri = new URI(spec);
            if (uri.isOpaque()) {
                throw new IllegalArgumentException("relative");
            }
            return Path.of(uri);
        } catch (URISyntaxException | IllegalArgumentException | FileSystemNotFoundException e) {
            throw new IllegalStateException("elioo.audit.tenancy.export-destination is not an absolute file:/dir", e);
        }
    }
}
