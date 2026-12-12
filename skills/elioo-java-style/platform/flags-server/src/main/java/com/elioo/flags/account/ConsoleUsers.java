package com.elioo.flags.account;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.elioo.flags.core.util.Ids;

/**
 * The console accounts, on {@code flags.console_user}. Names are stored lower case. An account is
 * disabled, never deleted, so there is no delete here.
 */
@Repository
public class ConsoleUsers {

    private static final String COLUMNS =
            "id, username, password_hash, enabled, must_change_password, failed_attempts, locked_until, "
                    + "credentials_version";

    private final JdbcClient jdbc;
    private final Clock clock;

    public ConsoleUsers(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<ConsoleUser> findByUsername(String username) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM flags.console_user WHERE username = :username")
                .param("username", lower(username))
                .query(ConsoleUsers::map)
                .optional();
    }

    /**
     * Every enabled account, each row locked until the caller's transaction ends. Two transactions
     * take the locks in the same order (by id), so they wait for each other and never deadlock; the
     * second sees the enabled accounts as the first left them.
     */
    public List<ConsoleUser> lockEnabled() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM flags.console_user WHERE enabled ORDER BY id FOR UPDATE")
                .query(ConsoleUsers::map)
                .list();
    }

    /** The account, its row locked until the caller's transaction ends. */
    public Optional<ConsoleUser> lockById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM flags.console_user WHERE id = :id FOR UPDATE")
                .param("id", id)
                .query(ConsoleUsers::map)
                .optional();
    }

    /** Every account, ordered by username. */
    public List<ConsoleUser> listAll() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM flags.console_user ORDER BY username")
                .query(ConsoleUsers::map)
                .list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM flags.console_user").query(Long.class).single();
    }

    /** Creates an enabled account; {@code createdBy} is the console user, or {@code system}. */
    public ConsoleUser create(String username, String passwordHash, boolean mustChangePassword, String createdBy) {
        UUID id = Ids.newId();
        String name = lower(username);
        jdbc.sql("""
                INSERT INTO flags.console_user (id, username, password_hash, enabled, must_change_password,
                                                failed_attempts, locked_until, created_by, created_at)
                VALUES (:id, :username, :hash, true, :mustChange, 0, NULL, :createdBy, :createdAt)""")
                .param("id", id)
                .param("username", name)
                .param("hash", passwordHash)
                .param("mustChange", mustChangePassword)
                .param("createdBy", createdBy)
                .param("createdAt", utc(Instant.now(clock)))
                .update();
        return new ConsoleUser(id, name, passwordHash, true, mustChangePassword, 0, null, 0);
    }

    /**
     * The person's own new password. Moves the credentials version, which ends the account's other
     * sessions; returns the new version, for the session that made the change to keep.
     */
    public long setPassword(UUID id, String passwordHash, boolean mustChangePassword) {
        return jdbc.sql("""
                UPDATE flags.console_user SET password_hash = :hash, must_change_password = :mustChange,
                    credentials_version = credentials_version + 1
                WHERE id = :id RETURNING credentials_version""")
                .param("hash", passwordHash)
                .param("mustChange", mustChangePassword)
                .param("id", id)
                .query(Long.class)
                .single();
    }

    /**
     * A temporary password set by another person: it must be changed, the account is unlocked, and
     * every session the account has ends (the credentials version moves).
     */
    public void resetPassword(UUID id, String passwordHash) {
        jdbc.sql("""
                UPDATE flags.console_user SET password_hash = :hash, must_change_password = true, failed_attempts = 0,
                    locked_until = NULL, credentials_version = credentials_version + 1
                WHERE id = :id""")
                .param("hash", passwordHash)
                .param("id", id)
                .update();
    }

    /**
     * Disabling moves the credentials version, so the account's sessions stay ended even if it is
     * enabled again before they make another request; enabling leaves the version as it is.
     */
    public void setEnabled(UUID id, boolean enabled) {
        jdbc.sql("""
                UPDATE flags.console_user SET enabled = :enabled,
                    credentials_version = CASE WHEN :enabled THEN credentials_version ELSE credentials_version + 1 END
                WHERE id = :id""")
                .param("enabled", enabled)
                .param("id", id)
                .update();
    }

    /** Adds one failed sign-in in a single statement, so two at once both count; returns the new count (0: no such account). */
    public int recordFailure(String username) {
        return jdbc.sql("""
                UPDATE flags.console_user SET failed_attempts = failed_attempts + 1
                WHERE username = :username RETURNING failed_attempts""")
                .param("username", lower(username))
                .query(Integer.class)
                .optional()
                .orElse(0);
    }

    /** Locks the account until {@code until} and starts its failure count again from 0. */
    public void lock(String username, Instant until) {
        jdbc.sql("UPDATE flags.console_user SET locked_until = :until, failed_attempts = 0 WHERE username = :username")
                .param("until", utc(until))
                .param("username", lower(username))
                .update();
    }

    public void recordSuccess(String username) {
        jdbc.sql("UPDATE flags.console_user SET failed_attempts = 0, locked_until = NULL WHERE username = :username")
                .param("username", lower(username))
                .update();
    }

    private static String lower(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static ConsoleUser map(ResultSet rs, int row) throws SQLException {
        OffsetDateTime lockedUntil = rs.getObject("locked_until", OffsetDateTime.class);
        return new ConsoleUser(rs.getObject("id", UUID.class), rs.getString("username"),
                rs.getString("password_hash"), rs.getBoolean("enabled"), rs.getBoolean("must_change_password"),
                rs.getInt("failed_attempts"), lockedUntil == null ? null : lockedUntil.toInstant(),
                rs.getLong("credentials_version"));
    }
}
