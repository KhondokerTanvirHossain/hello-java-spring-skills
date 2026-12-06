package com.elioo.audit.digest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("DigestSigner")
class DigestSignerTest {

    private static final byte[] KEY = "local-only-digest-key-0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final Instant AT = Instant.parse("2026-12-06T02:30:00Z");
    private static final List<HeadDigest.Head> HEADS = List.of(
            new HeadDigest.Head("appointment.audit.v1:0", 12, "a".repeat(64)),
            new HeadDigest.Head("console", 3, "b".repeat(64)));

    /*
     * The vector, produced once outside Java:
     *   json='{"createdAt":"2026-12-06T02:30:00.000000Z","heads":[{"lastHash":"aaa…a","lastSeq":12,
     *         "stream":"appointment.audit.v1:0"},{"lastHash":"bbb…b","lastSeq":3,"stream":"console"}]}'
     *   printf '%s' "$json" | openssl dgst -sha256 -hmac 'local-only-digest-key-0123456789abcdef'
     */
    private static final String SIGNATURE = "5fa8d726c59c020a3f351dcbf6399c279f9c62fa655dbf1637dd7d59855fb46c";

    @Test
    @DisplayName("a signed digest validates, and its signature is the HMAC of the canonical createdAt and heads")
    void signedDigestValidates() {
        DigestSigner signer = new DigestSigner(KEY);

        HeadDigest digest = signer.sign(AT, HEADS);

        assertThat(digest.signature()).isEqualTo(SIGNATURE);
        assertThat(digest.createdAt()).isEqualTo(AT);
        assertThat(digest.heads()).isEqualTo(HEADS);
        assertThat(signer.valid(digest)).isTrue();
        assertThat(signer.valid(HeadDigest.fromJson(digest.toJson()))).as("after a round trip through its file").isTrue();
    }

    @Test
    @DisplayName("a changed head, time or missing signature does not validate")
    void changedHeadInvalidates() {
        DigestSigner signer = new DigestSigner(KEY);
        HeadDigest digest = signer.sign(AT, HEADS);

        HeadDigest otherHash = new HeadDigest(AT, List.of(new HeadDigest.Head("appointment.audit.v1:0", 12, "c".repeat(64)),
                HEADS.get(1)), digest.signature());
        HeadDigest otherSeq = new HeadDigest(AT, List.of(new HeadDigest.Head("appointment.audit.v1:0", 11, "a".repeat(64)),
                HEADS.get(1)), digest.signature());
        HeadDigest headDropped = new HeadDigest(AT, List.of(HEADS.getFirst()), digest.signature());
        HeadDigest otherTime = new HeadDigest(AT.plusSeconds(1), HEADS, digest.signature());
        HeadDigest unsigned = new HeadDigest(AT, HEADS, null);

        assertThat(signer.valid(otherHash)).isFalse();
        assertThat(signer.valid(otherSeq)).isFalse();
        assertThat(signer.valid(headDropped)).isFalse();
        assertThat(signer.valid(otherTime)).isFalse();
        assertThat(signer.valid(unsigned)).isFalse();
    }

    @Test
    @DisplayName("a digest signed with another key does not validate")
    void otherKeyInvalidates() {
        HeadDigest digest = new DigestSigner(KEY).sign(AT, HEADS);
        DigestSigner other = new DigestSigner("another-local-digest-key-0123456789abcd".getBytes(StandardCharsets.UTF_8));

        assertThat(other.valid(digest)).isFalse();
    }

    @Test
    @DisplayName("a key shorter than 32 bytes is refused, and the refusal never quotes it")
    void shortKeyRefused() {
        assertThatThrownBy(() -> new DigestSigner("short-key".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32")
                .hasMessageNotContaining("short-key");
    }

    @Test
    @DisplayName("the file name carries the creation time in UTC to the second")
    void nameCarriesTheTime() {
        HeadDigest digest = new DigestSigner(KEY).sign(Instant.parse("2026-12-06T02:30:07.123Z"), HEADS);

        assertThat(digest.name()).isEqualTo("audit-heads-20261206T023007Z.json");
        assertThat(HeadDigest.isName(digest.name())).isTrue();
        assertThat(HeadDigest.isName("../audit-heads-20261206T023007Z.json")).isFalse();
    }
}
