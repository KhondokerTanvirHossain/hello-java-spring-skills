package com.elioo.audit.chain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.StreamResult;
import com.elioo.audit.digest.DigestDestination;
import com.elioo.audit.digest.DigestSigner;
import com.elioo.audit.digest.HeadDigest;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies the hash chains (GUIDE §17) against the database and the signed head digests. Per stream, in
 * one read-only, repeatable-read transaction (so an append made meanwhile is not half seen) that first waits
 * out any partition drop under way (so a drop is seen together with its anchors), rows read in
 * {@code seq} order across every monthly partition through a cursor, never the whole stream in memory:
 * <ul>
 *   <li>each row's hash is recomputed from the row as read back ({@code changes} with fractions as
 *       BigDecimal, times as instants), and must be the stored one ({@link Problem#HASH_MISMATCH});</li>
 *   <li>its {@code prev_hash} must be the previous row's hash; where the previous row is gone (a dropped
 *       partition), the {@code chain_anchor} at {@code seq − 1}; for seq 1, {@link ChainHash#GENESIS}
 *       ({@link Problem#PREV_HASH_MISMATCH}); none of them, the row before is {@link Problem#MISSING_ROW};</li>
 *   <li>{@code stream_head} must be the last row or anchor ({@link Problem#HEAD_MISMATCH});</li>
 *   <li>every digest's signature must hold ({@link Problem#DIGEST_SIGNATURE_INVALID}), and each of its
 *       heads must be the row or anchor at that seq ({@link Problem#DIGEST_MISMATCH}). A head whose row
 *       retention dropped without an anchor at that seq (a later anchor exists) is past checking.</li>
 * </ul>
 * <p>An anchor stands for rows only retention may remove, and only the owner can write one. So it is
 * trusted only where retention can explain the rows it stands for: where the stream's newest signed digest
 * from before the last of those rows was written (a head below its seq) is older than now − retention + 31
 * days. A digest younger than that proves the rows arrived too recently to be past retention; the gap is
 * then {@link Problem#MISSING_ROW} at its first missing seq. This holds for an anchor that bridges a gap, one
 * that {@code stream_head} names past the last row, and one that a digest's head is checked against.
 *
 * <p>The first problem per stream is reported, at its seq. Digests are read before the rows, so a digest
 * written meanwhile never names a row the snapshot cannot see.
 */
public class ChainVerifier {

    /**
     * Slack on the retention bound: partitions are dropped a whole month at a time, and a row is received a
     * little after it occurred.
     */
    private static final Period RETENTION_SLACK = Period.ofDays(31);
    /** Rows fetched per round trip: the cursor's window. */
    private static final int FETCH_SIZE = 500;
    private static final String ROWS = """
            SELECT stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action, actor,
                actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id,
                changes::text AS changes, purpose, prev_hash, hash
            FROM audit.audit_event WHERE stream = ? ORDER BY seq""";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final DigestDestination destination;
    private final DigestSigner signer;
    private final Clock clock;
    private final Period retention;
    /** Fractions as BigDecimal: a long fraction read as a double would hash differently from the one stored. */
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    /**
     * @param retention {@code elioo.audit.retention}: an anchor is trusted only over rows that could be this old
     */
    public ChainVerifier(DataSource dataSource, PlatformTransactionManager transactionManager,
            DigestDestination destination, DigestSigner signer, Clock clock, Period retention) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        this.jdbc.setFetchSize(FETCH_SIZE);
        this.snapshot = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.destination = Objects.requireNonNull(destination, "destination");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retention = Objects.requireNonNull(retention, "retention");
    }

    /** Every stream: those with a head, an anchor, a row, or a head in a digest; and every digest file. */
    public VerificationReport verifyAll() {
        Digests digests = readDigests();
        SortedSet<String> streams = new TreeSet<>(jdbc.queryForList("""
                SELECT stream FROM audit.stream_head
                UNION SELECT stream FROM audit.chain_anchor
                UNION SELECT DISTINCT stream FROM audit.audit_event""", String.class));
        streams.addAll(digests.heads().keySet());
        streams.addAll(digests.invalid().keySet());
        List<StreamResult> results = new ArrayList<>(verify(streams, digests));
        digests.rejected().forEach(name -> results.add(new StreamResult(name, 0, null, Problem.DIGEST_SIGNATURE_INVALID)));
        return report(results);
    }

    /** Every stream holding a row about that entity, each verified whole. */
    public VerificationReport verifyEntity(String entityType, UUID entityId) {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(entityId, "entityId");
        Digests digests = readDigests();
        SortedSet<String> streams = new TreeSet<>(jdbc.queryForList(
                "SELECT DISTINCT stream FROM audit.audit_event WHERE entity_type = ? AND entity_id = ?", String.class,
                entityType, entityId));
        return report(verify(streams, digests));
    }

    private VerificationReport report(List<StreamResult> results) {
        return new VerificationReport(results.stream().allMatch(StreamResult::intact), clock.instant(), results);
    }

    private List<StreamResult> verify(SortedSet<String> streams, Digests digests) {
        return streams.stream().map(stream -> snapshot.execute(status -> verifyStream(stream, digests))).toList();
    }

    private StreamResult verifyStream(String stream, Digests digests) {
        // First, before any statement that takes the snapshot: a retention run copies anchors and drops a
        // partition in one transaction holding ACCESS EXCLUSIVE on audit_event. A query that waited on that lock
        // would already hold a snapshot from before the commit, yet see the partition gone (the catalog is not
        // MVCC) without the anchors (chain_anchor is): a false MISSING_ROW. LOCK takes no snapshot, so the
        // snapshot is taken after the drop and sees it whole.
        jdbc.execute("LOCK TABLE audit.audit_event IN ACCESS SHARE MODE");
        Walk walk = new Walk(stream, digests);
        try (Stream<StoredRow> rows = jdbc.queryForStream(ROWS, (rs, rowNum) -> storedRow(rs), stream)) {
            Iterator<StoredRow> each = rows.iterator();
            while (each.hasNext()) {
                StreamResult broken = walk.accept(each.next());
                if (broken != null) {
                    return broken;
                }
            }
        }
        StreamResult head = checkHead(walk, digests);
        if (head != null) {
            return head;
        }
        StreamResult digest = checkDigests(walk, digests);
        return digest != null ? digest : new StreamResult(stream, walk.rowsChecked, null, null);
    }

    /** The rows of one stream, one at a time, in seq order. */
    private final class Walk {

        private final String stream;
        private final Digests digests;
        private long rowsChecked;
        private Long prevSeq;
        private String prevHash;

        Walk(String stream, Digests digests) {
            this.stream = stream;
            this.digests = digests;
        }

        /** Checks one row; the stream's result when it is broken, else null. */
        StreamResult accept(StoredRow row) {
            rowsChecked++;
            long seq = row.row().seq();
            String expectedPrev;
            if (prevSeq != null && seq <= prevSeq) {
                // A second row at a seq already seen: it cannot chain to the row before it.
                return broken(seq, Problem.PREV_HASH_MISMATCH);
            } else if (prevSeq != null && seq == prevSeq + 1) {
                expectedPrev = prevHash;
            } else if (prevSeq == null && seq == 1) {
                expectedPrev = ChainHash.GENESIS;
            } else {
                Optional<String> anchor = anchorAt(stream, seq - 1);
                if (anchor.isEmpty()) {
                    return broken(prevSeq != null ? prevSeq + 1 : firstMissing(stream, seq), Problem.MISSING_ROW);
                }
                if (!retentionExplains(stream, seq - 1, digests)) {
                    return broken(prevSeq != null ? prevSeq + 1 : 1, Problem.MISSING_ROW);
                }
                expectedPrev = anchor.get();
            }
            if (!expectedPrev.equals(row.prevHash())) {
                return broken(seq, Problem.PREV_HASH_MISMATCH);
            }
            if (!row.hash().equals(recomputed(row))) {
                return broken(seq, Problem.HASH_MISMATCH);
            }
            prevSeq = seq;
            prevHash = row.hash();
            return null;
        }

        StreamResult broken(long seq, Problem problem) {
            return new StreamResult(stream, rowsChecked, seq, problem);
        }
    }

    /** The row's hash from its fields; a row whose fields have no canonical form cannot be the one hashed. */
    private static String recomputed(StoredRow row) {
        try {
            return ChainHash.next(row.prevHash(), row.row());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * {@code stream_head} must be the newest of the last row read and the last anchor; an anchor past the last
     * row stands for the rows after it, and must be one retention explains.
     */
    private StreamResult checkHead(Walk walk, Digests digests) {
        Optional<Point> last = Stream.of(Optional.ofNullable(walk.prevSeq).map(seq -> new Point(seq, walk.prevHash)),
                        lastAnchor(walk.stream))
                .flatMap(Optional::stream)
                .max(Comparator.comparingLong(Point::seq));
        Optional<Point> head = jdbc.query("SELECT last_seq, last_hash FROM audit.stream_head WHERE stream = ?",
                (rs, rowNum) -> new Point(rs.getLong("last_seq"), rs.getString("last_hash")), walk.stream).stream()
                .findFirst();
        if (head.isEmpty()) {
            return last.map(point -> walk.broken(point.seq(), Problem.HEAD_MISMATCH)).orElse(null);
        }
        Point expected = last.orElse(new Point(0, ChainHash.GENESIS));
        if (!head.get().equals(expected)) {
            return walk.broken(head.get().seq(), Problem.HEAD_MISMATCH);
        }
        long lastRow = walk.prevSeq == null ? 0 : walk.prevSeq;
        if (expected.seq() > lastRow && !retentionExplains(walk.stream, expected.seq(), digests)) {
            return walk.broken(lastRow + 1, Problem.MISSING_ROW);
        }
        return null;
    }

    /** A signature that fails names its streams; then each signed head must be in the chain, lowest seq first. */
    private StreamResult checkDigests(Walk walk, Digests digests) {
        Long invalidAt = digests.invalid().get(walk.stream);
        if (invalidAt != null) {
            return walk.broken(invalidAt, Problem.DIGEST_SIGNATURE_INVALID);
        }
        List<HeadDigest.Head> heads = digests.heads().getOrDefault(walk.stream, List.of()).stream()
                .map(SignedHead::head)
                .sorted(Comparator.comparingLong(HeadDigest.Head::lastSeq))
                .toList();
        for (HeadDigest.Head head : heads) {
            StreamResult broken = check(walk, head, digests);
            if (broken != null) {
                return broken;
            }
        }
        return null;
    }

    /** One signed head against the row, or the anchor, at its seq; the stream's result when it fails, else null. */
    private StreamResult check(Walk walk, HeadDigest.Head head, Digests digests) {
        String stream = walk.stream;
        long seq = head.lastSeq();
        if (seq == 0) {
            return ChainHash.GENESIS.equals(head.lastHash()) ? null : walk.broken(seq, Problem.DIGEST_MISMATCH);
        }
        List<String> rows = jdbc.queryForList("SELECT hash FROM audit.audit_event WHERE stream = ? AND seq = ?",
                String.class, stream, seq);
        if (!rows.isEmpty()) {
            return rows.size() == 1 && rows.getFirst().equals(head.lastHash()) ? null
                    : walk.broken(seq, Problem.DIGEST_MISMATCH);
        }
        Optional<String> anchor = anchorAt(stream, seq);
        boolean accepted = anchor.isPresent() ? anchor.get().equals(head.lastHash())
                : Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM audit.chain_anchor WHERE stream = ? AND seq > ?)", Boolean.class,
                        stream, seq));
        if (!accepted) {
            return walk.broken(seq, Problem.DIGEST_MISMATCH);
        }
        if (!retentionExplains(stream, seq, digests)) {
            Long rowBefore = jdbc.queryForObject("SELECT max(seq) FROM audit.audit_event WHERE stream = ? AND seq < ?",
                    Long.class, stream, seq);
            return walk.broken(rowBefore == null ? 1 : rowBefore + 1, Problem.MISSING_ROW);
        }
        return null;
    }

    /**
     * Whether retention can explain the stream's rows up to {@code lastMissing} being gone: no valid digest
     * younger than now − retention + {@link #RETENTION_SLACK} has a head below it. Such a digest was signed
     * before that row arrived, so the row is younger than the digest and not yet past retention. A stream no
     * digest of that age names keeps the anchors it has.
     */
    private boolean retentionExplains(String stream, long lastMissing, Digests digests) {
        Instant bound = clock.instant().atOffset(ZoneOffset.UTC).minus(retention).plus(RETENTION_SLACK).toInstant();
        return digests.heads().getOrDefault(stream, List.of()).stream()
                .filter(signed -> signed.head().lastSeq() < lastMissing)
                .map(SignedHead::createdAt)
                .max(Comparator.naturalOrder())
                .map(newest -> !newest.isAfter(bound))
                .orElse(true);
    }

    private Optional<String> anchorAt(String stream, long seq) {
        return jdbc.queryForList("SELECT hash FROM audit.chain_anchor WHERE stream = ? AND seq = ?", String.class,
                stream, seq).stream().findFirst();
    }

    private Optional<Point> lastAnchor(String stream) {
        return jdbc.query("SELECT seq, hash FROM audit.chain_anchor WHERE stream = ? ORDER BY seq DESC LIMIT 1",
                (rs, rowNum) -> new Point(rs.getLong("seq"), rs.getString("hash")), stream).stream().findFirst();
    }

    /** The first seq missing before {@code seq}: just after the highest anchor below it, else 1. */
    private long firstMissing(String stream, long seq) {
        Long anchored = jdbc.queryForObject("SELECT max(seq) FROM audit.chain_anchor WHERE stream = ? AND seq < ?",
                Long.class, stream, seq);
        return anchored == null ? 1 : anchored + 1;
    }

    /**
     * Every digest the destination holds: the heads of those whose signature holds, by stream, each with its
     * digest's {@code createdAt}; for those
     * whose signature fails, each stream they name with the lowest seq named; the names of every digest
     * rejected, whether its signature fails or it is not a digest at all, so one that names no stream (or
     * whose heads were stripped) is still reported.
     */
    private Digests readDigests() {
        Map<String, List<SignedHead>> heads = new HashMap<>();
        Map<String, Long> invalid = new HashMap<>();
        List<String> rejected = new ArrayList<>();
        for (String name : destination.latestNames(Integer.MAX_VALUE)) {
            Optional<byte[]> bytes = destination.read(name);
            if (bytes.isEmpty()) {
                continue;
            }
            HeadDigest digest;
            try {
                digest = HeadDigest.fromJson(bytes.get());
            } catch (IllegalArgumentException e) {
                rejected.add(name);
                continue;
            }
            boolean valid = signer.valid(digest);
            if (!valid) {
                rejected.add(name);
            }
            for (HeadDigest.Head head : digest.heads()) {
                if (valid) {
                    heads.computeIfAbsent(head.stream(), stream -> new ArrayList<>())
                            .add(new SignedHead(head, digest.createdAt()));
                } else {
                    invalid.merge(head.stream(), head.lastSeq(), Math::min);
                }
            }
        }
        rejected.sort(Comparator.naturalOrder());
        return new Digests(heads, invalid, rejected);
    }

    private StoredRow storedRow(ResultSet rs) throws SQLException {
        ChainRow row = new ChainRow(rs.getString("stream"), rs.getLong("seq"), rs.getObject("audit_id", UUID.class),
                rs.getString("service"), rs.getString("service_version"), rs.getString("entity_type"),
                rs.getObject("entity_id", UUID.class), rs.getObject("subject_id", UUID.class), rs.getString("action"),
                rs.getString("actor"), rs.getString("actor_type"), Arrays.asList((String[]) rs.getArray("actor_roles").getArray()),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(), rs.getString("trace_id"),
                rs.getString("client_request_id"), mapper.readTree(rs.getString("changes")), rs.getString("purpose"));
        return new StoredRow(row, rs.getString("prev_hash"), rs.getString("hash"));
    }

    private record StoredRow(ChainRow row, String prevHash, String hash) {
    }

    private record Point(long seq, String hash) {
    }

    /** A head from a digest whose signature holds, with when that digest was made. */
    private record SignedHead(HeadDigest.Head head, Instant createdAt) {
    }

    private record Digests(Map<String, List<SignedHead>> heads, Map<String, Long> invalid, List<String> rejected) {
    }
}
