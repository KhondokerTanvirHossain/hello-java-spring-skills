package com.elioo.audit.digest;

import java.util.List;
import java.util.Optional;

/**
 * Where head digests are kept, outside the audit database (GUIDE §17): {@code elioo.audit.digest-destination},
 * an object-locked S3 bucket ({@link S3DigestDestination}) or a directory ({@link FileDigestDestination}).
 * A digest, once written, is never replaced.
 */
public interface DigestDestination {

    /**
     * Stores the digest under {@link HeadDigest#name()}.
     *
     * @throws IllegalStateException a digest of that name is already there
     */
    void write(HeadDigest digest);

    /**
     * Every digest, oldest first.
     *
     * @throws IllegalArgumentException a stored file is not a digest
     */
    List<HeadDigest> readAll();

    /** The stored bytes of the digest {@code name}; empty when the name is not a digest's or nothing is stored under it. */
    Optional<byte[]> read(String name);

    /** The names of the newest {@code n} digests, newest first. */
    List<String> latestNames(int n);
}
