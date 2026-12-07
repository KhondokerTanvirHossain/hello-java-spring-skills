package com.elioo.audit.cli;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.boot.ApplicationArguments;

import com.elioo.audit.UsageException;

/** The options the export and verify run modes share ({@code --elioo.audit.operator}, {@code --elioo.audit.out}) and the atomic file write. */
final class RunOptions {

    static final String OPERATOR = "elioo.audit.operator";
    static final String OUT = "elioo.audit.out";
    private static final Pattern OPERATOR_NAME = Pattern.compile("\\P{Cntrl}{1,200}");

    private RunOptions() {
    }

    /** The one value of {@code --name=value}; null when the option is absent. */
    static String single(ApplicationArguments arguments, String name) {
        List<String> values = arguments.getOptionValues(name);
        if (values == null) {
            return null;
        }
        if (values.size() != 1 || values.getFirst().isBlank()) {
            throw new UsageException("--" + name + " must be given once, with a value");
        }
        return values.getFirst().strip();
    }

    /** Who runs this: required, because the self-audit row names them. */
    static String operator(ApplicationArguments arguments) {
        String operator = single(arguments, OPERATOR);
        if (operator == null) {
            throw new UsageException("--" + OPERATOR + " is required: the audit row names who ran this");
        }
        if (!OPERATOR_NAME.matcher(operator).matches()) {
            throw new UsageException("--" + OPERATOR + " is not a name");
        }
        return operator;
    }

    /** Where the file goes: absolute; its directory must exist and be writable; an existing file is never overwritten. */
    static Path target(String value) {
        Path path = Path.of(value).toAbsolutePath().normalize();
        Path directory = path.getParent();
        if (directory == null || !Files.isDirectory(directory) || !Files.isWritable(directory)) {
            throw new UsageException("--" + OUT + " is not in a writable directory");
        }
        if (Files.exists(path)) {
            throw new UsageException("--" + OUT + " exists already: an audit file is never overwritten");
        }
        return path;
    }

    /** What writes the content of a file. */
    @FunctionalInterface
    interface Content {
        void writeTo(Writer writer) throws IOException;
    }

    /**
     * Writes {@code content} to {@code target} atomically: a temporary file in the same directory (owner-only,
     * the content is audit data), linked into place when whole (never replacing a file that appeared meanwhile). A failure leaves no file at {@code target} and
     * deletes the temporary one.
     */
    static void writeAtomically(Path target, Content content) throws IOException {
        Path temporary = Files.createTempFile(target.getParent(), ".audit-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                content.writeTo(writer);
            }
            // A hard link, not a rename: rename replaces a file that appeared since the check, a link fails
            // instead, so an existing audit file is never overwritten. The temporary name goes in the finally.
            try {
                Files.createLink(target, temporary);
            } catch (FileAlreadyExistsException e) {
                throw new IOException("--" + OUT + " appeared while the file was written; nothing was published", e);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
