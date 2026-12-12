package com.elioo.audit.tenant;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.TenantVerification;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.console.ActivitySearch;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.CsvExport;
import com.elioo.audit.core.util.Ids;
import com.elioo.audit.store.ActivityQueries;
import com.elioo.audit.store.AuditQueries;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A tenant's audit data, handed over (T§5.6 step 2, T§5.7, R5): one zip of {@code audit-events.csv} and
 * {@code activity-records.csv} (every row of the tenant, oldest first), {@code verification.json} (the tenant's chains
 * checked as of the export, {@link ChainVerifier#verifyTenantSnapshot}) and {@code manifest.json} (the tenant, the service
 * {@code audit}, the context {@code audit}, the command, the time, and each file's row count and SHA-256).
 *
 * <p>The chains are verified first, and each stream's events are read only up to the seq its verification saw, so
 * {@code verification.json} certifies the events CSV it ships with, whatever arrives during the export. The activity
 * records are not chained: they are read as they are.
 *
 * <p>A chain that does not verify is exported as it is, with {@code intact: false}: the hand-over is what the service
 * holds, and its verdict is part of it. The export never reads another tenant's rows (every query names the tenant) and
 * never replaces an object ({@link ExportDestination}). Rows are streamed, never held; the zip is built in a temporary
 * owner-only file, which is deleted whatever happens.
 */
@Slf4j
public class TenantExport {

    /** The object's name under {@code <slug>/<commandId>/}: service {@code audit}, context {@code audit}. */
    static final String OBJECT = "audit-audit.zip";
    static final String SERVICE = "audit";
    /** The actor of the console row an export of the registry's command leaves. */
    static final String ACTOR = "system:tenant-registry";
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    private final AuditQueries events;
    private final ActivityQueries activity;
    private final ChainVerifier verifier;
    private final ConsoleAuditor auditor;
    private final ExportDestination destination;
    private final JsonMapper mapper;
    private final Clock clock;

    public TenantExport(AuditQueries events, ActivityQueries activity, ChainVerifier verifier, ConsoleAuditor auditor,
            ExportDestination destination, JsonMapper mapper, Clock clock) {
        this.events = Objects.requireNonNull(events, "events");
        this.activity = Objects.requireNonNull(activity, "activity");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.destination = Objects.requireNonNull(destination, "destination");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Where an export is and what it is: the object's URI, the SHA-256 of the zip (hex) and its size in bytes.
     */
    public record ExportedFile(String location, String sha256, long bytes) {
    }

    /**
     * The registry's export: the zip at {@code <destination>/<tenant>/<commandId>/audit-audit.zip}. Recorded first as an
     * {@code EXPORT} row of the console stream, for the registry: no row, no export.
     *
     * @throws ExportExistsException the command's object is there already; nothing was written
     * @throws IllegalArgumentException {@code tenantId} is not a tenant slug
     */
    public ExportedFile export(String tenantId, UUID commandId) {
        requireSlug(tenantId);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("tenant", tenantId);
        query.put("commandId", commandId.toString());
        auditor.record(ConsoleAuditor.Action.EXPORT, ACTOR, List.of(), null, query);
        Path zip = null;
        try {
            zip = temporaryZip(null);
            write(tenantId, commandId, zip);
            String location = destination.put(tenantId + "/" + commandId + "/" + OBJECT, zip);
            ExportedFile exported = new ExportedFile(location, sha256(zip), Files.size(zip));
            log.info("Tenant export written: tenant={} commandId={} bytes={}", tenantId, commandId, exported.bytes());
            return exported;
        } catch (IOException e) {
            throw new UncheckedIOException("the export could not be built", e);
        } finally {
            delete(zip);
        }
    }

    /**
     * The run mode's export: the same zip at {@code target}, whole or not at all, never replacing a file. The caller
     * records who ran it.
     *
     * @throws IllegalArgumentException {@code tenantId} is not a tenant slug
     * @throws ExportExistsException    a file is at {@code target}
     */
    public void exportTo(String tenantId, Path target) {
        requireSlug(tenantId);
        Path zip = null;
        try {
            zip = temporaryZip(target.toAbsolutePath().getParent());
            write(tenantId, Ids.newId(), zip);
            FileExportDestination.publish(zip, target.toAbsolutePath().normalize());
        } catch (FileAlreadyExistsException e) {
            throw new ExportExistsException(target.getFileName().toString());
        } catch (IOException e) {
            throw new UncheckedIOException("the export could not be written", e);
        } finally {
            delete(zip);
        }
    }

    private static void requireSlug(String tenantId) {
        if (tenantId == null || !SLUG.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("tenantId: not a tenant slug");
        }
    }

    private static Path temporaryZip(Path directory) throws IOException {
        var owner = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        return directory == null ? Files.createTempFile("tenant-export-", ".zip", owner)
                : Files.createTempFile(directory, ".audit-export-", ".zip", owner);
    }

    private static void delete(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.warn("A temporary export file was not deleted, {}", e.getClass().getSimpleName());
            }
        }
    }

    /** What one file of the zip is, for the manifest. */
    private record Part(String name, long rows, String sha256) {
    }

    private void write(String tenantId, UUID commandId, Path zipFile) throws IOException {
        Instant createdAt = Instant.now(clock);
        List<Part> parts = new ArrayList<>();
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipFile))) {
            // Verify first, then read each stream only up to the seq the verification saw: the CSV is what was verified.
            TenantVerification verified = verifier.verifyTenantSnapshot(tenantId);
            parts.add(entry(zip, "audit-events.csv", writer -> {
                writer.write(CsvExport.columnRow());
                AtomicLong rows = new AtomicLong();
                events.streamVerified(tenantId, verified.lastSeq(), row -> {
                    try {
                        writer.write(CsvExport.row(row));
                        rows.incrementAndGet();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                return rows.get();
            }));
            parts.add(entry(zip, "activity-records.csv", writer -> {
                writer.write(CsvExport.activityColumnRow());
                AtomicLong rows = new AtomicLong();
                activity.stream(new ActivitySearch(null, null, null, Instant.EPOCH, null, 0, tenantId), row -> {
                    try {
                        writer.write(CsvExport.activityRow(row));
                        rows.incrementAndGet();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                return rows.get();
            }));
            VerificationReport report = verified.report();
            parts.add(entry(zip, "verification.json", writer -> {
                writer.write(mapper.writeValueAsString(verification(report)));
                return report.streams().size();
            }));
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(mapper.writeValueAsBytes(manifest(tenantId, commandId, createdAt, parts)));
            zip.closeEntry();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** What fills one file of the zip; the number of rows it wrote. */
    @FunctionalInterface
    private interface Content {
        long writeTo(Writer writer) throws IOException;
    }

    private Part entry(ZipOutputStream zip, String name, Content content) throws IOException {
        MessageDigest digest = sha256Digest();
        zip.putNextEntry(new ZipEntry(name));
        long rows;
        try (Writer writer = new OutputStreamWriter(new Hashing(zip, digest), StandardCharsets.UTF_8)) {
            rows = content.writeTo(writer);
        }
        zip.closeEntry();
        return new Part(name, rows, HexFormat.of().formatHex(digest.digest()));
    }

    /** What goes into an entry is hashed on the way; closing it ends neither the entry nor the zip. */
    private static final class Hashing extends OutputStream {

        private final OutputStream out;
        private final MessageDigest digest;

        Hashing(OutputStream out, MessageDigest digest) {
            this.out = out;
            this.digest = digest;
        }

        @Override
        public void write(int b) throws IOException {
            digest.update((byte) b);
            out.write(b);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            digest.update(bytes, offset, length);
            out.write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.flush();
        }
    }

    /**
     * {@code {"intact", "streams": [{"stream", "rows", "firstBrokenSeq", "problem", "removal"}], "verifiedAt"}}; a
     * stream removed with its tenant has {@code "removal": {"commandId", "removedAt"}}, every other one null.
     */
    private ObjectNode verification(VerificationReport report) {
        ObjectNode node = mapper.createObjectNode();
        node.put("intact", report.intact());
        ArrayNode streams = node.putArray("streams");
        for (VerificationReport.StreamResult result : report.streams()) {
            ObjectNode stream = streams.addObject();
            stream.put("stream", result.stream());
            stream.put("rows", result.rowsChecked());
            if (result.firstBrokenSeq() == null) {
                stream.putNull("firstBrokenSeq");
            } else {
                stream.put("firstBrokenSeq", result.firstBrokenSeq());
            }
            if (result.problem() == null) {
                stream.putNull("problem");
            } else {
                stream.put("problem", result.problem().name());
            }
            if (result.removal() == null) {
                stream.putNull("removal");
            } else {
                ObjectNode removal = stream.putObject("removal");
                removal.put("commandId", result.removal().commandId().toString());
                removal.put("removedAt", result.removal().removedAt().toString());
            }
        }
        node.put("verifiedAt", report.checkedAt().toString());
        return node;
    }

    /** {@code {"tenantId", "service", "context", "commandId", "createdAt", "files": [{"name", "rows", "sha256"}]}} (R5). */
    private ObjectNode manifest(String tenantId, UUID commandId, Instant createdAt, List<Part> parts) {
        ObjectNode node = mapper.createObjectNode();
        node.put("tenantId", tenantId);
        node.put("service", SERVICE);
        node.put("context", SERVICE);
        node.put("commandId", commandId.toString());
        node.put("createdAt", createdAt.toString());
        ArrayNode files = node.putArray("files");
        for (Part part : parts) {
            ObjectNode file = files.addObject();
            file.put("name", part.name());
            file.put("rows", part.rows());
            file.put("sha256", part.sha256());
        }
        return node;
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest = sha256Digest();
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }
}
