package com.elioo.audit.tenant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;

/**
 * A directory ({@code file:/dir}): the export is copied to a temporary file beside its place, owner-only (it is audit
 * data), then hard-linked into place. A link fails where a rename would replace, so an object that appeared meanwhile
 * is never overwritten.
 */
final class FileExportDestination implements ExportDestination {

    private final Path directory;

    FileExportDestination(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
    }

    @Override
    public String put(String key, Path file) {
        Path target = directory.resolve(key).normalize();
        if (!target.startsWith(directory)) {
            throw new IllegalArgumentException("the key leaves the destination");
        }
        try {
            Files.createDirectories(target.getParent());
            publish(file, target);
        } catch (FileAlreadyExistsException e) {
            throw new ExportExistsException(key);
        } catch (IOException e) {
            throw new UncheckedIOException("the export could not be written", e);
        }
        return target.toUri().toString();
    }

    /**
     * Puts a copy of {@code source} at {@code target}, whole or not at all.
     *
     * @throws FileAlreadyExistsException a file is at {@code target}; it is untouched
     */
    static void publish(Path source, Path target) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".audit-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.createLink(target, temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
