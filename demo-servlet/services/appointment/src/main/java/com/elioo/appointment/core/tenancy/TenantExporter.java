package com.elioo.appointment.core.tenancy;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.postgresql.PGConnection;

import com.elioo.appointment.core.migrate.MigrateProperties;

import tools.jackson.databind.json.JsonMapper;

/**
 * Exports one tenant's schema of this service's context (P51, R21; plan 2 R5). As the migrator
 * ({@code elioo.migrate.username}, {@code migrator_<service>}) acting as {@code tenant_owner}, in one read-only
 * repeatable-read transaction, so every table is read at the same moment: one {@code <table>.csv} per table of
 * {@code t_<slug>} ({@code pg_tables}, Liquibase's two excluded; {@code COPY … TO STDOUT WITH (FORMAT csv, HEADER)}),
 * then {@code manifest.json} {@code {"tenantId","service","context","commandId","createdAt","files":[{"name","rows",
 * "sha256"}]}}, zipped and written to {@code <slug>/<commandId>/<service>-<context>.zip} at the destination. Only the
 * tenant's schema is read: {@code ref} and {@code platform} rows are never exported. The zip is made in the temporary
 * directory first and removed once written.
 */
public final class TenantExporter {

    private static final String TABLES = "SELECT tablename FROM pg_tables WHERE schemaname = ?"
            + " AND tablename NOT IN ('databasechangelog', 'databasechangeloglock') ORDER BY tablename";

    private final TenancyProperties tenancy;
    private final MigrateProperties migrate;
    private final TenantDirectory directory;
    private final String service;
    private final Clock clock;
    private final JsonMapper mapper;

    /** What an export wrote: where, the zip's SHA-256 (hex) and its size in bytes. */
    public record Exported(String location, String sha256, long bytes) {
    }

    /** A tenant with no placement for this service's context: nothing of it is here to export. */
    public static final class NotPlacedException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        NotPlacedException() {
            super("The tenant has no placement for this context");
        }
    }

    /** The tenant's schema could not be read; the cause (the driver's exception) names the failure. */
    public static final class ExportFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ExportFailedException(Throwable cause) {
            super("The tenant's schema could not be exported", cause);
        }
    }

    /**
     * What a log line or a result may say about a failed export: the simple class name of the error under the exporter's
     * own wrappers (the driver's or the file system's), never a message (D17).
     */
    public static String errorOf(Throwable e) {
        boolean wrapper = e instanceof ExportFailedException || e instanceof UncheckedIOException;
        return (wrapper && e.getCause() != null ? e.getCause() : e).getClass().getSimpleName();
    }

    /**
     * @param service the service ({@code spring.application.name}), in the key and the manifest
     * @param clock   the manifest's {@code createdAt} (D2: time comes from the injected clock)
     */
    public TenantExporter(TenancyProperties tenancy, MigrateProperties migrate, TenantDirectory directory, String service,
            Clock clock, JsonMapper mapper) {
        this.tenancy = Objects.requireNonNull(tenancy, "tenancy");
        this.migrate = Objects.requireNonNull(migrate, "migrate");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.service = Objects.requireNonNull(service, "service");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /** The service's context ({@code elioo.tenancy.context}): a tenant is exported only where it is placed for it. */
    public String context() {
        return tenancy.context();
    }

    /** The service ({@code spring.application.name}). */
    public String service() {
        return service;
    }

    /**
     * The tenant's placement in {@code context}, when the directory holds one and has not removed the tenant: only such a
     * tenant is exported.
     */
    static Optional<TenantRecord.Placement> placement(TenantDirectory directory, String tenantId, String context) {
        return directory.find(tenantId)
                .filter(record -> record.status() != TenantStatus.REMOVED)
                .flatMap(record -> record.placementFor(context));
    }

    /**
     * Exports the tenant's schema in this context under {@code commandId}.
     *
     * @throws NotPlacedException     the directory places the tenant elsewhere, or not at all
     * @throws IllegalStateException  {@code "exists"}: the key was taken, by an earlier run of the same command
     * @throws ExportFailedException  the schema could not be read
     * @throws UncheckedIOException   the zip could not be made
     * @throws IllegalArgumentException the slug is not of its form
     */
    public Exported export(String tenantId, UUID commandId, ExportDestination to) {
        String key = ExportDestination.key(tenantId, commandId, service, context());
        TenantRecord.Placement placement = placement(directory, tenantId, context()).orElseThrow(NotPlacedException::new);
        String schema = TenantNames.schema(tenantId);
        if (!schema.equals(placement.schema())) {
            throw new IllegalStateException("The placement's schema is not the tenant's");
        }
        Path zip = null;
        try {
            zip = Files.createTempFile("elioo-export-", ".zip");
            MessageDigest whole = sha256();
            try (OutputStream file = new DigestOutputStream(Files.newOutputStream(zip), whole)) {
                writeZip(file, placement.database(), schema, tenantId, commandId);
            }
            String sha256 = HexFormat.of().formatHex(whole.digest());
            long bytes = Files.size(zip);
            return new Exported(Objects.requireNonNull(to, "to").write(key, zip), sha256, bytes);
        } catch (SQLException e) {
            throw new ExportFailedException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            deleteQuietly(zip);
        }
    }

    private void writeZip(OutputStream out, String alias, String schema, String tenantId, UUID commandId)
            throws IOException, SQLException {
        Instant createdAt = clock.instant();
        List<Map<String, Object>> files = new ArrayList<>();
        try (ZipOutputStream zip = new ZipOutputStream(out); Connection migrator = connect(alias)) {
            migrator.setAutoCommit(false);
            migrator.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            migrator.setReadOnly(true);
            try (Statement statement = migrator.createStatement()) {
                statement.execute("SET LOCAL ROLE tenant_owner");
            }
            for (String table : tables(migrator, schema)) {
                String name = table + ".csv";
                zip.putNextEntry(entry(name, createdAt));
                MessageDigest digest = sha256();
                // The entry's stream stays open: the zip goes on after it.
                DigestOutputStream csv = new DigestOutputStream(new KeptOpen(zip), digest);
                long rows = migrator.unwrap(PGConnection.class).getCopyAPI().copyOut(
                        "COPY " + quote(schema) + "." + quote(table) + " TO STDOUT WITH (FORMAT csv, HEADER)", csv);
                csv.flush();
                zip.closeEntry();
                Map<String, Object> file = new LinkedHashMap<>();
                file.put("name", name);
                file.put("rows", rows);
                file.put("sha256", HexFormat.of().formatHex(digest.digest()));
                files.add(file);
            }
            migrator.commit();
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("tenantId", tenantId);
            manifest.put("service", service);
            manifest.put("context", context());
            manifest.put("commandId", commandId.toString());
            manifest.put("createdAt", createdAt.toString());
            manifest.put("files", files);
            zip.putNextEntry(entry("manifest.json", createdAt));
            zip.write(mapper.writeValueAsBytes(manifest));
            zip.closeEntry();
        }
    }

    /** The tenant schema's tables, by name, without Liquibase's own two. */
    private static List<String> tables(Connection migrator, String schema) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (PreparedStatement statement = migrator.prepareStatement(TABLES)) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    tables.add(rows.getString(1));
                }
            }
        }
        return tables;
    }

    private Connection connect(String alias) throws SQLException {
        TenantDatabase database = tenancy.databases().get(alias);
        if (database == null) {
            throw new IllegalStateException("The database alias is not configured");
        }
        return DriverManager.getConnection(database.jdbcUrl(), migrate.username(), migrate.password());
    }

    private static ZipEntry entry(String name, Instant createdAt) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(createdAt.toEpochMilli());
        return entry;
    }

    /** A quoted SQL identifier: a table's name is the database's, so it is quoted whatever it holds. */
    private static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing", e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // A temporary file left behind holds a zip that was also written out, or none.
        }
    }

    /** Passes every write on, and closes nothing: a zip entry's writer must not close the zip. */
    private static final class KeptOpen extends FilterOutputStream {

        KeptOpen(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
