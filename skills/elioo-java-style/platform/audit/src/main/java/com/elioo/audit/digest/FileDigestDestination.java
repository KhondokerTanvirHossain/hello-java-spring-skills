package com.elioo.audit.digest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Digests as files in one directory ({@code file:/dir}). Each file is created new and never replaced.
 * The directory itself gives no write-once guarantee: it is for local runs and for a mount that the
 * platform makes immutable; production keeps digests on an object-locked bucket.
 */
public final class FileDigestDestination implements DigestDestination {

    private final Path directory;

    public FileDigestDestination(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    public Path directory() {
        return directory;
    }

    @Override
    public void write(HeadDigest digest) {
        try {
            Files.createDirectories(directory);
            Files.write(directory.resolve(digest.name()), digest.toJson(), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        } catch (FileAlreadyExistsException e) {
            throw new IllegalStateException("digest " + digest.name() + " is already written", e);
        } catch (IOException e) {
            throw new UncheckedIOException("could not write digest " + digest.name(), e);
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
            return Optional.of(Files.readAllBytes(directory.resolve(name)));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read digest " + name, e);
        }
    }

    @Override
    public List<String> latestNames(int n) {
        return names().sorted(Comparator.reverseOrder()).limit(n).toList();
    }

    private Stream<String> names() {
        if (!Files.isDirectory(directory)) {
            return Stream.empty();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).filter(HeadDigest::isName).toList().stream();
        } catch (IOException e) {
            throw new UncheckedIOException("could not list the digests in " + directory, e);
        }
    }
}
