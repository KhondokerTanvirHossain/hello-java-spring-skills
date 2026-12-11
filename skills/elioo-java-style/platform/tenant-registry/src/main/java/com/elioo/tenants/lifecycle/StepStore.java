package com.elioo.tenants.lifecycle;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The steps of each tenant's two processes in {@code registry.tenant_step}. A step's row is rewritten as it moves;
 * each move is one statement or one transaction, so a crash leaves a state the runner can resume from.
 */
public class StepStore {

    private static final String COLUMNS = "tenant_id, process, step, position, state, attempt, attempt_started_at,"
            + " finished_at, waiting_until, waiting_reason, error, detail::text AS detail";
    private static final String OPEN = "state NOT IN ('done', 'skipped')";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper mapper;

    public StepStore(JdbcClient jdbc, TransactionTemplate tx, JsonMapper mapper) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
    }

    /** Lays out the steps of a process as pending, at positions 0 to n-1. A step that has a row is left as it is. */
    public void start(String tenantId, Process process, List<String> steps) {
        tx.executeWithoutResult(status -> {
            for (int position = 0; position < steps.size(); position++) {
                jdbc.sql("INSERT INTO registry.tenant_step (tenant_id, process, step, position, state)"
                                + " VALUES (:tenant, :process, :step, :position, 'pending') ON CONFLICT DO NOTHING")
                        .param("tenant", tenantId).param("process", process.json()).param("step", steps.get(position))
                        .param("position", position).update();
            }
        });
    }

    /** Every step of the tenant, processes apart, in order. */
    public List<StepRow> of(String tenantId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant_step WHERE tenant_id = :tenant"
                        + " ORDER BY process DESC, position")
                .param("tenant", tenantId).query(this::row).list();
    }

    /** The first step of the process that is not done or skipped. */
    public Optional<StepRow> current(String tenantId, Process process) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant_step WHERE tenant_id = :tenant AND process = :process"
                        + " AND " + OPEN + " ORDER BY position LIMIT 1")
                .param("tenant", tenantId).param("process", process.json()).query(this::row).optional();
    }

    /** One step of the tenant's process. */
    public Optional<StepRow> find(String tenantId, Process process, String step) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant_step WHERE tenant_id = :tenant AND process = :process"
                        + " AND step = :step")
                .param("tenant", tenantId).param("process", process.json()).param("step", step).query(this::row).optional();
    }

    /** The tenants with a step still open, the oldest tenant first. */
    public List<String> openTenants() {
        return jdbc.sql("SELECT s.tenant_id FROM registry.tenant_step s JOIN registry.tenant t ON t.id = s.tenant_id"
                        + " WHERE s." + OPEN + " GROUP BY s.tenant_id, t.created_at ORDER BY t.created_at, s.tenant_id")
                .query(String.class).list();
    }

    /**
     * Starts a run: the step is running. A pending step is a new attempt; a waiting step that is run again keeps its
     * attempt. A failed step is never begun: only {@link #retry} moves it back to pending.
     *
     * @return what the step is told, with the detail it left
     * @throws IllegalStateException the step has no row, or is running, failed, done or skipped
     */
    public StepRun begin(String tenantId, Process process, String step, Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        StepRun run = tx.execute(status -> {
            StepRow row = jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant_step WHERE tenant_id = :tenant"
                            + " AND process = :process AND step = :step FOR UPDATE")
                    .param("tenant", tenantId).param("process", process.json()).param("step", step).query(this::row)
                    .optional().orElseThrow(() -> new IllegalStateException("no step " + step + " for " + tenantId));
            boolean again = row.state() == StepState.WAITING;
            if (!again && row.state() != StepState.PENDING) {
                throw new IllegalStateException("step " + step + " of " + tenantId + " is " + row.state().json());
            }
            int attempt = again ? row.attempt() : row.attempt() + 1;
            Instant started = again && row.attemptStartedAt() != null ? row.attemptStartedAt() : at;
            jdbc.sql("UPDATE registry.tenant_step SET state = 'running', attempt = :attempt, attempt_started_at = :started,"
                            + " waiting_until = NULL, waiting_reason = NULL, error = NULL"
                            + " WHERE tenant_id = :tenant AND process = :process AND step = :step")
                    .param("attempt", attempt).param("started", Timestamp.from(started)).param("tenant", tenantId)
                    .param("process", process.json()).param("step", step).update();
            return new StepRun(process, step, attempt, started, row.detail());
        });
        return run;
    }

    /** Records what a run did. */
    public void finish(String tenantId, Process process, String step, StepResult result, Instant now) {
        Timestamp at = Timestamp.from(now.truncatedTo(ChronoUnit.MICROS));
        switch (result) {
            case StepResult.Done done -> update(tenantId, process, step,
                    "state = 'done', finished_at = :at, waiting_until = NULL, waiting_reason = NULL, error = NULL,"
                            + " detail = COALESCE(CAST(:detail AS jsonb), detail)", at, null, null, json(done.detail()));
            case StepResult.Waiting waiting -> update(tenantId, process, step,
                    "state = 'waiting', waiting_until = :until, waiting_reason = :reason,"
                            + " detail = COALESCE(CAST(:detail AS jsonb), detail)", at,
                    waiting.until() == null ? null : Timestamp.from(waiting.until().truncatedTo(ChronoUnit.MICROS)),
                    waiting.reason(), json(waiting.detail()));
            case StepResult.Skipped skipped -> {
                ObjectNode detail = mapper.createObjectNode().put("reason", skipped.reason());
                update(tenantId, process, step, "state = 'skipped', finished_at = :at, waiting_until = NULL,"
                        + " waiting_reason = NULL, error = NULL, detail = CAST(:detail AS jsonb)", at, null, null, json(detail));
            }
        }
    }

    /** Records a failed run; the text is {@link StepErrors#describe}, never a raw message. */
    public void fail(String tenantId, Process process, String step, String error, Instant now) {
        update(tenantId, process, step, "state = 'failed', finished_at = :at, error = :reason, waiting_until = NULL,"
                + " waiting_reason = NULL", Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)), null, error, null);
    }

    /**
     * Skips every step of the process that is not done or skipped, as one change that waits for any step being begun
     * (the rows are locked), and keeps the reason as the step's detail. Used when offboarding replaces provisioning.
     *
     * @return how many steps were skipped
     * @throws AppException {@code CONFLICT} when a step of the process is running; nothing is changed
     */
    public int supersede(String tenantId, Process process, String reason, Instant now) {
        Timestamp at = Timestamp.from(now.truncatedTo(ChronoUnit.MICROS));
        return tx.execute(status -> {
            List<String> states = jdbc.sql("SELECT state FROM registry.tenant_step WHERE tenant_id = :tenant"
                            + " AND process = :process FOR UPDATE")
                    .param("tenant", tenantId).param("process", process.json()).query(String.class).list();
            if (states.contains(StepState.RUNNING.json())) {
                throw new AppException(ErrorCode.CONFLICT, "tenant " + tenantId + " has a step running");
            }
            return jdbc.sql("UPDATE registry.tenant_step SET state = 'skipped', finished_at = :at, waiting_until = NULL,"
                            + " waiting_reason = NULL, error = NULL, detail = CAST(:detail AS jsonb)"
                            + " WHERE tenant_id = :tenant AND process = :process AND " + OPEN)
                    .param("at", at).param("detail", json(mapper.createObjectNode().put("reason", reason)))
                    .param("tenant", tenantId).param("process", process.json()).update();
        });
    }

    /** Puts a tenant's failed steps back to pending, keeping the attempt and the detail; false when none had failed. */
    public boolean retry(String tenantId) {
        return jdbc.sql("UPDATE registry.tenant_step SET state = 'pending', error = NULL WHERE tenant_id = :tenant AND state = 'failed'")
                .param("tenant", tenantId).update() > 0;
    }

    /**
     * Marks a failed step skipped, with the reason as its detail ({@code {"reason": …}}), so the engine goes on past it. The
     * row is changed only while it is failed; the caller holds the tenant's row lock.
     *
     * @return false when the step is not failed (nothing is changed)
     */
    public boolean skipFailed(String tenantId, Process process, String step, String reason, Instant now) {
        return jdbc.sql("UPDATE registry.tenant_step SET state = 'skipped', finished_at = :at, error = NULL, waiting_until = NULL,"
                        + " waiting_reason = NULL, detail = CAST(:detail AS jsonb)"
                        + " WHERE tenant_id = :tenant AND process = :process AND step = :step AND state = 'failed'")
                .param("at", Timestamp.from(now.truncatedTo(ChronoUnit.MICROS)))
                .param("detail", json(mapper.createObjectNode().put("reason", reason)))
                .param("tenant", tenantId).param("process", process.json()).param("step", step).update() > 0;
    }

    /** A waiting step is due at once (the hand-over was confirmed). */
    public void wake(String tenantId, Process process, String step) {
        jdbc.sql("UPDATE registry.tenant_step SET state = 'pending', waiting_until = NULL, waiting_reason = NULL"
                        + " WHERE tenant_id = :tenant AND process = :process AND step = :step AND state = 'waiting'")
                .param("tenant", tenantId).param("process", process.json()).param("step", step).update();
    }

    /** Sets every running step back to pending, with its attempt: the process that ran it is gone. */
    public int recoverRunning() {
        return jdbc.sql("UPDATE registry.tenant_step SET state = 'pending' WHERE state = 'running'").update();
    }

    private void update(String tenantId, Process process, String step, String set, Timestamp at, Timestamp until,
            String text, String detail) {
        int rows = jdbc.sql("UPDATE registry.tenant_step SET " + set + " WHERE tenant_id = :tenant AND process = :process"
                        + " AND step = :step AND state = 'running'")
                .param("at", at).param("until", until).param("reason", text).param("error", text).param("detail", detail)
                .param("tenant", tenantId).param("process", process.json()).param("step", step).update();
        if (rows == 0) {
            throw new IllegalStateException("step " + step + " of " + tenantId + " is not running");
        }
    }

    private String json(JsonNode node) {
        return node == null ? null : mapper.writeValueAsString(node);
    }

    private StepRow row(ResultSet rs, int n) throws SQLException {
        String detail = rs.getString("detail");
        JsonNode node;
        try {
            node = detail == null ? null : mapper.readTree(detail);
        } catch (JacksonException e) {
            throw new SQLException("tenant_step.detail is not JSON", e);
        }
        return new StepRow(rs.getString("tenant_id"), Process.of(rs.getString("process")), rs.getString("step"),
                rs.getInt("position"), StepState.of(rs.getString("state")), rs.getInt("attempt"),
                instant(rs, "attempt_started_at"), instant(rs, "finished_at"), instant(rs, "waiting_until"),
                rs.getString("waiting_reason"), rs.getString("error"), node);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
