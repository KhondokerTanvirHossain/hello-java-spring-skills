package com.elioo.audit.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.Period;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import software.amazon.awssdk.services.s3.S3Client;

/** Where digests go and what signs them: anything but the two forms, or no key, refuses the start. */
@DisplayName("DigestConfig")
class DigestConfigTest {

    private static final Period RETENTION = Period.ofYears(7);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-06T02:30:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("file:/dir is a directory of digest files")
    void fileDestination() {
        DigestDestination destination = DigestConfig.destination("file:/var/audit/digests", () -> mock(S3Client.class),
                RETENTION, CLOCK);

        assertThat(destination).isInstanceOfSatisfying(FileDigestDestination.class,
                file -> assertThat(file.directory()).isEqualTo(Path.of("/var/audit/digests")));
    }

    @Test
    @DisplayName("s3://bucket/prefix is that bucket, under that prefix; s3://bucket alone has none")
    void s3Destination() {
        DigestDestination prefixed = DigestConfig.destination("s3://audit-digests/prod/heads/", () -> mock(S3Client.class),
                RETENTION, CLOCK);
        DigestDestination bare = DigestConfig.destination("s3://audit-digests", () -> mock(S3Client.class),
                RETENTION, CLOCK);

        assertThat(prefixed).isInstanceOfSatisfying(S3DigestDestination.class, s3 -> {
            assertThat(s3.bucket()).isEqualTo("audit-digests");
            assertThat(s3.prefix()).isEqualTo("prod/heads/");
        });
        assertThat(bare).isInstanceOfSatisfying(S3DigestDestination.class, s3 -> assertThat(s3.prefix()).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "/var/audit", "file:relative/dir", "http://audit-digests/x", "s3://",
        "s3:///prefix", "s3://Audit_Digests/x", "S3://audit-digests"})
    @DisplayName("an empty destination or one of neither form refuses the start, naming the setting")
    void otherDestinationsRefused(String spec) {
        assertThatThrownBy(() -> DigestConfig.destination(spec, () -> mock(S3Client.class), RETENTION, CLOCK))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_DIGEST_DESTINATION");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    @DisplayName("an empty key refuses the start, naming the setting")
    void missingKeyRefused(String key) {
        assertThatThrownBy(() -> DigestConfig.signer(key))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_DIGEST_KEY");
    }

    @Test
    @DisplayName("a key under 32 bytes refuses the start, naming the setting and never quoting the key")
    void shortKeyRefused() {
        assertThatThrownBy(() -> DigestConfig.signer("only-twenty-chars-xx"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AUDIT_DIGEST_KEY")
                .hasMessageNotContaining("only-twenty-chars-xx");
    }

    @Test
    @DisplayName("a key of 32 bytes or more signs")
    void keySigns() {
        assertThat(DigestConfig.signer("local-only-digest-key-0123456789abcdef")).isNotNull();
    }
}
