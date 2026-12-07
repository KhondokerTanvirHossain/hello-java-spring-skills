package com.elioo.audit.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("FileDigestDestination")
class FileDigestDestinationTest {

    private static final DigestSigner SIGNER =
            new DigestSigner("local-only-digest-key-0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final List<HeadDigest.Head> HEADS = List.of(new HeadDigest.Head("console", 3, "b".repeat(64)));

    @TempDir
    Path dir;

    @Test
    @DisplayName("written digests read back, oldest first; the latest names come newest first")
    void writesAndReadsBack() {
        FileDigestDestination destination = new FileDigestDestination(dir.resolve("digests"));
        HeadDigest first = SIGNER.sign(Instant.parse("2026-12-05T02:30:00Z"), HEADS);
        HeadDigest second = SIGNER.sign(Instant.parse("2026-12-06T02:30:00Z"), HEADS);

        destination.write(second);
        destination.write(first);

        assertThat(destination.readAll()).containsExactly(first, second);
        assertThat(destination.latestNames(1)).containsExactly(second.name());
        assertThat(destination.latestNames(5)).containsExactly(second.name(), first.name());
        assertThat(destination.read(first.name())).hasValueSatisfying(
                bytes -> assertThat(HeadDigest.fromJson(bytes)).isEqualTo(first));
    }

    @Test
    @DisplayName("a digest is never overwritten")
    void overwriteRefused() {
        FileDigestDestination destination = new FileDigestDestination(dir);
        HeadDigest digest = SIGNER.sign(Instant.parse("2026-12-06T02:30:00Z"), HEADS);
        destination.write(digest);

        assertThatThrownBy(() -> destination.write(digest)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a name that is not a digest's, or one not written, reads as nothing; other files are not listed")
    void readsOnlyDigestNames() throws Exception {
        FileDigestDestination destination = new FileDigestDestination(dir.resolve("digests"));
        destination.write(SIGNER.sign(Instant.parse("2026-12-06T02:30:00Z"), HEADS));
        Files.writeString(dir.resolve("secret.txt"), "not a digest");
        Files.writeString(dir.resolve("digests").resolve("notes.txt"), "not a digest");

        assertThat(destination.read("../secret.txt")).isEmpty();
        assertThat(destination.read("audit-heads-20200101T000000Z.json")).isEmpty();
        assertThat(destination.latestNames(10)).containsExactly("audit-heads-20261206T023000Z.json");
    }
}
