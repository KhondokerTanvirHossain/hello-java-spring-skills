package com.elioo.audit.chain;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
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
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.StreamResult;
import com.elioo.audit.digest.DigestDestination;
import com.elioo.audit.digest.DigestSigner;
import com.elioo.audit.digest.HeadDigest;

import lombok.extern.slf4j.Slf4j;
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
 *       retention dropped without an anchor at that seq (a later anchor exists) is past checking;</li>
 *   <li>a tenant's rows, in a stream {@code <slug>/…}, must name that tenant in {@code tenant_id}, and the rows of
 *       any other stream none ({@link Problem#TENANT_MISMATCH});</li>
 *   <li>a stream removed with its tenant ({@code tenant_removal}) has no rows and no head: it is reported as removed,
 *       by the command and at the time recorded there (never as intact), when no signed head of it is past the removed
 *       head ({@link Problem#REMOVED_HEAD_MISMATCH}). Every removed stream is listed, by every verification that covers
 *       its tenant.</li>
 * </ul>
 * <p>An anchor stands for rows only retention may remove, and only the owner can write one. So it is
 * trusted only where retention can explain the rows it stands for: where the newest valid digest from before
 * the last of those rows was written is older than now − retention + 31 days. A valid digest holds a head for
 * every stream, the one it lists or, for a stream it does not name, 0; it is "from before" a row when that head
 * is below the row's seq. A digest younger than the bound proves the rows arrived too recently to be past
 * retention; the gap is then {@link Problem#MISSING_ROW} at its first missing seq. This holds for an anchor
 * that bridges a gap, one that {@code stream_head} names past the last row, and one that a digest's head is
 * checked against. The one case left open: rows removed before any digest was signed after them, while every
 * digest signed is older than the bound.
 *
 * <p>The first problem per stream is reported, at its seq. Digests are read before the rows, so a digest
 * written meanwhile never names a row the snapshot cannot see.
 */
@Slf4j
public class ChainVerifier {

    /**
     * Slack on the retention bound: partitions are dropped a whole month at a time, and a row is received a
     * little after it occurred.
     */
    private static final Period RETENTION_SLACK = Period.ofDays(31);
    /** Rows fetched per round trip: the cursor's window. */
    private static final int FETCH_SIZE = 500;
    /** The {@code tenant} of {@link #verifyEntity(String, UUID, String)} that stands for no tenant. */
    public static final String NO_TENANT = "-";
    /** A tenant's slug: the prefix of its streams, up to the first slash. */
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    /**
     * Every stream with a head, an anchor, an event or a removal record. Events and anchors are walked as a loose index
     * scan on the leading column of their primary key: each step is one index probe for the next stream, so the first
     * answer does not wait for a scan of the whole table, which {@code SELECT DISTINCT stream} would (and the pool's
     * socket timeout would cut it). A removed stream is listed so a verification names its removal.
     */
    private static final String STREAMS = """
            WITH RECURSIVE event_streams AS (
                SELECT min(stream) AS stream FROM audit.audit_event
                UNION ALL
                SELECT (SELECT min(stream) FROM audit.audit_event WHERE stream > event_streams.stream)
                FROM event_streams WHERE event_streams.stream IS NOT NULL
            ), anchor_streams AS (
                SELECT min(stream) AS stream FROM audit.chain_anchor
                UNION ALL
                SELECT (SELECT min(stream) FROM audit.chain_anchor WHERE stream > anchor_streams.stream)
                FROM anchor_streams WHERE anchor_streams.stream IS NOT NULL
            )
            SELECT stream FROM audit.stream_head
            UNION SELECT stream FROM anchor_streams WHERE stream IS NOT NULL
            UNION SELECT stream FROM event_streams WHERE stream IS NOT NULL
            UNION SELECT stream FROM audit.tenant_removal""";
    private static final String ROWS = """
            SELECT stream, seq, audit_id, service, service_version, entity_type, entity_id, subject_id, action, actor,
                actor_type, actor_roles, occurred_at, received_at, trace_id, client_request_id,
                changes::text AS changes, purpose, prev_hash, hash, tenant_id
            FROM audit.audit_event WHERE stream = ? ORDER BY seq""";

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final DigestDestination destination;
    private final DigestSigner signer;
    private final Clock clock;
    private final Period retention;
    /** The network timeout verify reads with, in place of the pool's: a scan may compute for longer than that. */
    private final int networkTimeoutMillis;
    /** Fractions as BigDecimal: a long fraction read as a double would hash differently from the one stored. */
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    /**
     * @param retention {@code elioo.audit.retention}: an anchor is trusted only over rows that could be this old
     * @param verifySocketTimeout {@code elioo.audit.verify.socket-timeout}: the longest verify waits on the
     *                          database for one answer, in place of the pool's socketTimeout (zero: without bound)
     */
    public ChainVerifier(DataSource dataSource, PlatformTransactionManager transactionManager,
            DigestDestination destination, DigestSigner signer, Clock clock, Period retention,
            Duration verifySocketTimeout) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
        this.jdbc.setFetchSize(FETCH_SIZE);
        this.snapshot = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.destination = Objects.requireNonNull(destination, "destination");
        this.signer = Objects.requireNonNull(signer, "signer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retention = Objects.requireNonNull(retention, "retention");
        this.networkTimeoutMillis = (int) Math.min(
                Objects.requireNonNull(verifySocketTimeout, "verifySocketTimeout").toMillis(), Integer.MAX_VALUE);
    }

    /** Every stream: those with a head, an anchor, a row, a removal record or a head in a digest; and every digest file. */
    public VerificationReport verifyAll() {
        Digests digests = readDigests();
        SortedSet<String> streams = new TreeSet<>(inSnapshot(() -> jdbc.queryForList(STREAMS, String.class)));
        streams.addAll(digests.heads().keySet());
        streams.addAll(digests.invalid().keySet());
        return report(verify(streams, digests), digests);
    }

    /** Every stream holding a row about that entity, each verified whole. */
    public VerificationReport verifyEntity(String entityType, UUID entityId) {
        return verifyEntity(entityType, entityId, null);
    }

    /**
     * As {@link #verifyEntity(String, UUID)}, only the streams whose rows about the entity name {@code tenant}: a
     * slug, {@value #NO_TENANT} for rows with no tenant, or null for any (what a user reading across tenants gets).
     */
    public VerificationReport verifyEntity(String entityType, UUID entityId, String tenant) {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(entityId, "entityId");
        Digests digests = readDigests();
        String scope = tenant == null ? "" : NO_TENANT.equals(tenant) ? " AND tenant_id IS NULL" : " AND tenant_id = ?";
        Object[] args = tenant == null || NO_TENANT.equals(tenant) ? new Object[] {entityType, entityId}
                : new Object[] {entityType, entityId, tenant};
        SortedSet<String> streams = new TreeSet<>(inSnapshot(() -> jdbc.queryForList(
                "SELECT DISTINCT stream FROM audit.audit_event WHERE entity_type = ? AND entity_id = ?" + scope,
                String.class, args)));
        return report(verify(streams, digests), digests);
    }

    /** Every stream of no tenant (no {@code /} in its name): those with a head, an anchor, a row, or a head in a digest. */
    public VerificationReport verifyUntenanted() {
        Digests digests = readDigests();
        SortedSet<String> streams = new TreeSet<>(inSnapshot(() -> jdbc.queryForList(
                "SELECT stream FROM (" + STREAMS + ") s WHERE position('/' in stream) = 0", String.class)));
        digests.heads().keySet().stream().filter(stream -> !stream.contains("/")).forEach(streams::add);
        digests.invalid().keySet().stream().filter(stream -> !stream.contains("/")).forEach(streams::add);
        return report(verify(streams, digests), digests);
    }

    /**
     * Every stream of one tenant, {@code <slug>/…}: those with a head, an anchor, a row, a removal record or a head in
     * a digest, each verified whole; a stream removed with its tenant is checked against the heads recorded then.
     *
     * @throws IllegalArgumentException {@code tenantId} is not a tenant slug
     */
    public VerificationReport verifyTenant(String tenantId) {
        return verifyTenantSnapshot(tenantId).report();
    }

    /**
     * As {@link #verifyTenant}, with each stream's highest seq in the snapshot it was verified in (see
     * {@link TenantVerification}): what a tenant export reads its rows up to, so that what it ships is what was verified.
     *
     * @throws IllegalArgumentException {@code tenantId} is not a tenant slug
     */
    public TenantVerification verifyTenantSnapshot(String tenantId) {
        if (tenantId == null || !SLUG.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("tenantId: not a tenant slug");
        }
        String prefix = tenantId + "/";
        Digests digests = readDigests();
        SortedSet<String> streams = new TreeSet<>(inSnapshot(() -> jdbc.queryForList(
                "SELECT stream FROM (" + STREAMS + ") s WHERE starts_with(stream, ?) UNION"
                        + " SELECT stream FROM audit.tenant_removal WHERE tenant_id = ?", String.class, prefix,
                tenantId)));
        digests.heads().keySet().stream().filter(stream -> stream.startsWith(prefix)).forEach(streams::add);
        digests.invalid().keySet().stream().filter(stream -> stream.startsWith(prefix)).forEach(streams::add);
        Map<String, Long> lastSeq = new HashMap<>();
        List<StreamResult> results = streams.stream().map(stream -> inSnapshot(() -> {
            StreamResult result = verifyStream(stream, digests);
            // The same transaction, so the same snapshot as the walk: no row the walk could not see.
            Long last = jdbc.queryForObject("SELECT max(seq) FROM audit.audit_event WHERE stream = ?", Long.class, stream);
            if (last != null) {
                lastSeq.put(stream, last);
            }
            return result;
        })).toList();
        return new TenantVerification(report(results, digests), lastSeq);
    }

    /**
     * The streams' results, then every digest rejected, under its own name, as {@link Problem#DIGEST_SIGNATURE_INVALID}:
     * in every scope, as a rejected digest cannot be told apart by the streams it named (it may not parse, or name none),
     * so it may have named a stream of this one, which is then not fully checked. A digest's name holds no tenant's data.
     */
    private VerificationReport report(List<StreamResult> streams, Digests digests) {
        List<StreamResult> results = new ArrayList<>(streams);
        digests.rejected().forEach(name -> results.add(new StreamResult(name, 0, null, Problem.DIGEST_SIGNATURE_INVALID)));
        return new VerificationReport(results.stream().noneMatch(StreamResult::broken), clock.instant(), results);
    }

    private List<StreamResult> verify(SortedSet<String> streams, Digests digests) {
        return streams.stream().map(stream -> inSnapshot(() -> verifyStream(stream, digests))).toList();
    }

    /** One read-only, repeatable-read transaction, its connection on the verify network timeout. */
    private <T> T inSnapshot(Supplier<T> work) {
        return snapshot.execute(status -> withNetworkTimeout(work));
    }

    /**
     * Runs {@code work} on the transaction's connection with its network timeout set to the verify's, and puts
     * the pool's back afterwards, also when {@code work} fails: the connection returns to the pool as it came.
     */
    private <T> T withNetworkTimeout(Supplier<T> work) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            int pooled;
            try {
                pooled = connection.getNetworkTimeout();
                connection.setNetworkTimeout(Runnable::run, networkTimeoutMillis);
            } catch (SQLException e) {
                throw new CannotGetJdbcConnectionException("Cannot set the verify network timeout", e);
            }
            try {
                return work.get();
            } finally {
                try {
                    connection.setNetworkTimeout(Runnable::run, pooled);
                } catch (SQLException e) {
                    // A connection that cannot take its timeout back is a dead one (the work may have timed out
                    // on it); the pool drops it on return. Never hide the work's own failure.
                    log.warn("Could not restore the pooled network timeout: {}", e.toString());
                }
            }
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private StreamResult verifyStream(String stream, Digests digests) {
        // First, before any statement that takes the snapshot: a retention run copies anchors and drops a
        // partition in one transaction holding ACCESS EXCLUSIVE on audit_event. A query that waited on that lock
        // would already hold a snapshot from before the commit, yet see the partition gone (the catalog is not
        // MVCC) without the anchors (chain_anchor is): a false MISSING_ROW. LOCK takes no snapshot, so the
        // snapshot is taken after the drop and sees it whole.
        jdbc.execute("LOCK TABLE audit.audit_event IN ACCESS SHARE MODE");
        StreamResult removed = checkRemoved(stream, digests);
        if (removed != null) {
            return removed;
        }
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

    /**
     * A stream removed with its tenant has no rows, no head and no anchor; what it was is in {@code tenant_removal}.
     * It is removed (0 rows, with the command and time of its removal; never intact) when every signed head of it is at
     * or below the removed head, with the same hash at it; a digest naming more is {@link Problem#REMOVED_HEAD_MISMATCH}.
     * Null when the stream was not removed, or has rows, a head or an anchor again (then it is verified as any stream).
     */
    private StreamResult checkRemoved(String stream, Digests digests) {
        Optional<RemovedStream> removed = jdbc.query(
                "SELECT last_seq, last_hash, command_id, removed_at FROM audit.tenant_removal WHERE stream = ?",
                (rs, rowNum) -> new RemovedStream(new Point(rs.getLong("last_seq"), rs.getString("last_hash")),
                        new VerificationReport.Removal(rs.getObject("command_id", UUID.class),
                                rs.getObject("removed_at", OffsetDateTime.class).toInstant())), stream).stream()
                .findFirst();
        if (removed.isEmpty()) {
            return null;
        }
        boolean present = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM audit.audit_event WHERE stream = ?)
                    OR EXISTS (SELECT 1 FROM audit.stream_head WHERE stream = ?)
                    OR EXISTS (SELECT 1 FROM audit.chain_anchor WHERE stream = ?)""", Boolean.class, stream, stream,
                stream));
        if (present) {
            return null;
        }
        Long invalidAt = digests.invalid().get(stream);
        if (invalidAt != null) {
            return new StreamResult(stream, 0, invalidAt, Problem.DIGEST_SIGNATURE_INVALID);
        }
        Point last = removed.get().last();
        List<HeadDigest.Head> heads = digests.heads().getOrDefault(stream, List.of()).stream()
                .map(SignedHead::head)
                .sorted(Comparator.comparingLong(HeadDigest.Head::lastSeq))
                .toList();
        for (HeadDigest.Head head : heads) {
            boolean beyond = head.lastSeq() > last.seq();
            boolean differs = head.lastSeq() == last.seq() && !head.lastHash().equals(last.hash());
            if (beyond || differs) {
                return new StreamResult(stream, 0, head.lastSeq(), Problem.REMOVED_HEAD_MISMATCH);
            }
        }
        return new StreamResult(stream, 0, null, null, removed.get().removal());
    }

    /** The tenant a stream names: the slug before its first slash; null for a stream of no tenant. */
    private static String tenantOf(String stream) {
        int slash = stream.indexOf('/');
        return slash < 0 ? null : stream.substring(0, slash);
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
            if (!Objects.equals(tenantOf(stream), row.tenantId())) {
                return broken(seq, Problem.TENANT_MISMATCH);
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
     * younger than now − retention + {@link #RETENTION_SLACK} has a head below it. A valid digest holds a head
     * for every stream: the one it lists, or 0 for a stream it does not name (the stream had no rows when it was
     * signed). A digest with a head below {@code lastMissing} was signed before that row arrived, so the row is
     * younger than the digest and not yet past retention. {@code true} only when no valid digest at all has such
     * a head: with none signed before the rows (a service whose digests all postdate them, or none), an anchor
     * cannot be told from a forged one, and is trusted.
     */
    private boolean retentionExplains(String stream, long lastMissing, Digests digests) {
        Instant bound = clock.instant().atOffset(ZoneOffset.UTC).minus(retention).plus(RETENTION_SLACK).toInstant();
        return digests.valid().stream()
                .filter(signed -> signed.lastSeqOf(stream) < lastMissing)
                .map(ValidDigest::createdAt)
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
     * Every digest the destination holds: those whose signature holds, each with its {@code createdAt} and its
     * heads (also by stream, each with that {@code createdAt}); for those whose signature fails, each stream they name with the lowest seq named; the names of every digest
     * rejected, whether its signature fails or it is not a digest at all, so one that names no stream (or
     * whose heads were stripped) is still reported.
     */
    private Digests readDigests() {
        Map<String, List<SignedHead>> heads = new HashMap<>();
        List<ValidDigest> valid = new ArrayList<>();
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
            boolean signatureHolds = signer.valid(digest);
            if (!signatureHolds) {
                rejected.add(name);
            } else {
                Map<String, Long> lastSeqs = new HashMap<>();
                digest.heads().forEach(head -> lastSeqs.merge(head.stream(), head.lastSeq(), Math::min));
                valid.add(new ValidDigest(digest.createdAt(), lastSeqs));
            }
            for (HeadDigest.Head head : digest.heads()) {
                if (signatureHolds) {
                    heads.computeIfAbsent(head.stream(), stream -> new ArrayList<>())
                            .add(new SignedHead(head, digest.createdAt()));
                } else {
                    invalid.merge(head.stream(), head.lastSeq(), Math::min);
                }
            }
        }
        rejected.sort(Comparator.naturalOrder());
        return new Digests(heads, valid, invalid, rejected);
    }

    private StoredRow storedRow(ResultSet rs) throws SQLException {
        ChainRow row = new ChainRow(rs.getString("stream"), rs.getLong("seq"), rs.getObject("audit_id", UUID.class),
                rs.getString("service"), rs.getString("service_version"), rs.getString("entity_type"),
                rs.getObject("entity_id", UUID.class), rs.getObject("subject_id", UUID.class), rs.getString("action"),
                rs.getString("actor"), rs.getString("actor_type"), Arrays.asList((String[]) rs.getArray("actor_roles").getArray()),
                rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                rs.getObject("received_at", OffsetDateTime.class).toInstant(), rs.getString("trace_id"),
                rs.getString("client_request_id"), mapper.readTree(rs.getString("changes")), rs.getString("purpose"));
        return new StoredRow(row, rs.getString("prev_hash"), rs.getString("hash"), rs.getString("tenant_id"));
    }

    private record StoredRow(ChainRow row, String prevHash, String hash, String tenantId) {
    }

    private record Point(long seq, String hash) {
    }

    /** A {@code tenant_removal} row: the head the stream ended at, and the removal that took it. */
    private record RemovedStream(Point last, VerificationReport.Removal removal) {
    }

    /** A head from a digest whose signature holds, with when that digest was made. */
    private record SignedHead(HeadDigest.Head head, Instant createdAt) {
    }

    /** A digest whose signature holds: when it was made, and the head it names per stream (none named is 0). */
    private record ValidDigest(Instant createdAt, Map<String, Long> lastSeqs) {

        long lastSeqOf(String stream) {
            return lastSeqs.getOrDefault(stream, 0L);
        }
    }

    private record Digests(Map<String, List<SignedHead>> heads, List<ValidDigest> valid, Map<String, Long> invalid,
            List<String> rejected) {
    }
}
