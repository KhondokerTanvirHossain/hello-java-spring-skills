package com.elioo.appointment.core.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The static changelog reader behind the allowlist checks (P52 R10). */
@DisplayName("ChangelogSchema")
class ChangelogSchemaTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("a rename and an add replay in changelog order")
    void renameColumnFollowsOrder() {
        master("db/changelog/db.changelog-master.yaml", "db/changelog/a.sql", "db/changelog/b.sql", "db/changelog/c.sql");
        sql("db/changelog/a.sql", "a", "CREATE TABLE app.visit (id uuid NOT NULL, note text, PRIMARY KEY (id));");
        sql("db/changelog/b.sql", "b", "ALTER TABLE app.visit RENAME COLUMN note TO remark;");
        sql("db/changelog/c.sql", "c", "ALTER TABLE app.visit ADD COLUMN IF NOT EXISTS status text, DROP COLUMN id;");

        ChangelogSchema.TableShape visit = ChangelogSchema.read(tmp).table("visit").orElseThrow();

        assertThat(visit.columns()).containsExactlyInAnyOrder("remark", "status");
        assertThat(visit.folder()).isEqualTo("root");
    }

    @Test
    @DisplayName("a primary key from a named constraint, with a comma inside a column type")
    void primaryKeyFromConstraint() {
        master("db/changelog/db.changelog-master.yaml", "db/changelog/a.sql");
        sql("db/changelog/a.sql", "a", """
                CREATE TABLE app.reading (
                    tenant_part  text NOT NULL,   -- a comment, with a comma
                    id           uuid NOT NULL,
                    value        numeric(10, 2) NOT NULL DEFAULT 0,
                    CONSTRAINT reading_pkey PRIMARY KEY (tenant_part, id),
                    CONSTRAINT reading_value_chk CHECK (value >= 0)
                );
                COMMENT ON TABLE app.reading IS 'a; b -- not a comment';
                ALTER TABLE app.reading RENAME COLUMN id TO reading_id;
                """);

        ChangelogSchema.TableShape reading = ChangelogSchema.read(tmp).table("reading").orElseThrow();

        assertThat(reading.primaryKey()).containsExactly("tenant_part", "reading_id");
        assertThat(reading.columns()).containsExactlyInAnyOrder("tenant_part", "reading_id", "value");
    }

    @Test
    @DisplayName("column types follow CREATE, ADD COLUMN, ALTER COLUMN TYPE and RENAME COLUMN")
    void columnTypesFollowTheChangelogs() {
        master("db/changelog/db.changelog-master.yaml", "db/changelog/a.sql", "db/changelog/b.sql");
        sql("db/changelog/a.sql", "a", """
                CREATE TABLE app.visit (
                    id      uuid NOT NULL PRIMARY KEY,
                    note    character varying(32) NOT NULL DEFAULT 'x, y',
                    amount  NUMERIC( 10, 2 ) DEFAULT 0,
                    seen_at timestamp with time zone,
                    tags    text[] NOT NULL
                );
                """);
        sql("db/changelog/b.sql", "b", """
                ALTER TABLE app.visit ADD COLUMN kind text NOT NULL DEFAULT 'a', ALTER COLUMN note TYPE varchar(64) USING note::varchar;
                ALTER TABLE app.visit ALTER COLUMN amount SET DATA TYPE numeric(12,2);
                ALTER TABLE app.visit RENAME COLUMN seen_at TO happened_at;
                """);

        ChangelogSchema.TableShape visit = ChangelogSchema.read(tmp).table("visit").orElseThrow();

        assertThat(visit.types()).containsOnly(Map.entry("id", "uuid"), Map.entry("note", "varchar(64)"),
                Map.entry("amount", "numeric(12,2)"), Map.entry("happened_at", "timestamp with time zone"),
                Map.entry("tags", "text[]"), Map.entry("kind", "text"));
    }

    @Test
    @DisplayName("tables created from the tenant, ref and platform masters are unqualified and remember their folder")
    void tenantFolderTablesAreUnqualified() {
        master("db/changelog/db.changelog-master.yaml", "db/changelog/a.sql");
        sql("db/changelog/a.sql", "a", "CREATE TABLE app.plain (id uuid PRIMARY KEY);");
        master("db/changelog/tenant/db.changelog-tenant.yaml", "db/changelog/tenant/t.sql");
        sql("db/changelog/tenant/t.sql", "t", "CREATE TABLE appointment (id uuid NOT NULL, reason text);\n"
                + "ALTER TABLE appointment ADD COLUMN slot text;");
        master("db/changelog/ref/db.changelog-ref.yaml", "db/changelog/ref/r.sql");
        sql("db/changelog/ref/r.sql", "r", "CREATE TABLE ref.country (id uuid PRIMARY KEY);");
        master("db/changelog/platform/db.changelog-platform.yaml", "db/changelog/platform/p.sql");
        sql("db/changelog/platform/p.sql", "p", "CREATE TABLE platform.plan_limit (id uuid PRIMARY KEY);");

        ChangelogSchema schema = ChangelogSchema.read(tmp);

        assertThat(schema.table("appointment").orElseThrow().folder()).isEqualTo("tenant");
        assertThat(schema.table("appointment").orElseThrow().columns()).containsExactlyInAnyOrder("id", "reason", "slot");
        assertThat(schema.table("country").orElseThrow().folder()).isEqualTo("ref");
        assertThat(schema.table("plan_limit").orElseThrow().folder()).isEqualTo("platform");
        assertThat(schema.table("plain").orElseThrow().folder()).isEqualTo("root");
        assertThat(schema.table("app.plain")).isEmpty();
    }

    @Test
    @DisplayName("an ALTER TABLE this reader cannot replay, on a table asked for, throws and names the changeset")
    void unreadableAlterOnAllowlistedTableThrows() {
        sql("db/changelog/a.sql", "a", "CREATE TABLE app.visit (id uuid PRIMARY KEY);\n"
                + "CREATE TABLE app.other (id uuid PRIMARY KEY);");
        sql("db/changelog/b.sql", "move-visit", "ALTER TABLE app.visit SET SCHEMA archive;");
        master("db/changelog/db.changelog-master.yaml", "db/changelog/a.sql", "db/changelog/b.sql");

        ChangelogSchema schema = ChangelogSchema.read(tmp);

        assertThatThrownBy(() -> schema.table("visit")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db/changelog/b.sql test:move-visit").hasMessageContaining("visit");
        assertThat(schema.table("other")).isPresent();
    }

    private void master(String path, String... includes) {
        StringBuilder yaml = new StringBuilder("databaseChangeLog:\n");
        for (String include : includes) {
            yaml.append("  - include:\n      file: ").append(include).append('\n');
        }
        write(path, yaml.toString());
    }

    private void sql(String path, String changeset, String body) {
        write(path, "--liquibase formatted sql\n\n--changeset test:" + changeset + "\n" + body + "\n");
    }

    private void write(String relative, String content) {
        try {
            Path file = tmp.resolve(relative);
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
