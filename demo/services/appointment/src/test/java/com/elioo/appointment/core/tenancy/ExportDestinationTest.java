package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Where a tenant export goes (P51, R21): {@code file:/dir} or {@code s3://bucket/prefix}, under the key
 * {@code <slug>/<commandId>/<service>-<context>.zip}; an existing key is never overwritten.
 */
@DisplayName("ExportDestination")
class ExportDestinationTest {

    private static final UUID COMMAND = UUID.fromString("0193a4b2-7c1e-7b8a-9f64-2a1d5e8c9b03");

    @TempDir
    Path temp;

    @Test
    @DisplayName("file:/dir and s3://bucket/prefix are parsed: a key lands under the directory, or under the prefix")
    void parsesFileAndS3() throws Exception {
        ExportDestination file = ExportDestination.parse("file:" + temp);
        Path zip = Files.writeString(temp.resolve("export.zip"), "zip bytes", StandardCharsets.UTF_8);

        String location = file.write("alpha/" + COMMAND + "/meds-meds.zip", zip);

        Path written = temp.resolve("alpha").resolve(COMMAND.toString()).resolve("meds-meds.zip");
        assertThat(location).isEqualTo("file:" + written);
        assertThat(file.location("alpha/" + COMMAND + "/meds-meds.zip")).isEqualTo(location);
        assertThat(written).hasContent("zip bytes");
        assertThat(ExportDestination.parse("file://" + temp).location("k.zip")).isEqualTo("file:" + temp.resolve("k.zip"));

        assertThat(ExportDestination.parse("s3://tenant-exports/exports/2026").location("alpha/k.zip"))
                .isEqualTo("s3://tenant-exports/exports/2026/alpha/k.zip");
        assertThat(ExportDestination.parse("s3://tenant-exports/exports/").location("alpha/k.zip"))
                .isEqualTo("s3://tenant-exports/exports/alpha/k.zip");
        assertThat(ExportDestination.parse("s3://tenant-exports").location("alpha/k.zip"))
                .isEqualTo("s3://tenant-exports/alpha/k.zip");
    }

    @Test
    @DisplayName("any other value is refused, naming the setting")
    void refusesOtherSchemes() {
        for (String value : new String[] {null, "", "  ", "ftp://host/dir", "/var/exports", "file:relative/dir",
            "s3://", "s3://Tenant-Exports/x", "s3://a/x", "https://bucket.example.org/x"}) {
            assertThatThrownBy(() -> ExportDestination.parse(value)).as(String.valueOf(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("elioo.export.destination");
        }
    }

    @Test
    @DisplayName("the key is <slug>/<commandId>/<service>-<context>.zip, of a valid slug only")
    void keyIsSlugCommandServiceContext() {
        assertThat(ExportDestination.key("north-clinic", COMMAND, "meds", "meds"))
                .isEqualTo("north-clinic/" + COMMAND + "/meds-meds.zip");
        assertThat(ExportDestination.key("alpha", COMMAND, "appointment", "booking"))
                .isEqualTo("alpha/" + COMMAND + "/appointment-booking.zip");
        assertThatThrownBy(() -> ExportDestination.key("../alpha", COMMAND, "meds", "meds"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExportDestination.key("alpha", COMMAND, "meds", "Meds/x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a file key that exists is never overwritten: IllegalStateException \"exists\", the file unchanged")
    void fileNeverOverwrites() throws Exception {
        ExportDestination file = ExportDestination.parse("file:" + temp.resolve("exports"));
        Path first = Files.writeString(temp.resolve("first.zip"), "first", StandardCharsets.UTF_8);
        Path second = Files.writeString(temp.resolve("second.zip"), "second", StandardCharsets.UTF_8);
        String key = ExportDestination.key("alpha", COMMAND, "meds", "meds");
        file.write(key, first);

        assertThatThrownBy(() -> file.write(key, second)).isInstanceOf(IllegalStateException.class).hasMessage("exists");

        assertThat(temp.resolve("exports").resolve(key)).hasContent("first");
        try (var left = Files.list(temp.resolve("exports/alpha/" + COMMAND))) {
            assertThat(left).as("no part file left behind").hasSize(1);
        }
    }
}
