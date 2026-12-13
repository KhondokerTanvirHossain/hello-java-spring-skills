package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.elioo.flags.account.AccountService;
import com.elioo.flags.account.BootstrapAdmin;
import com.elioo.flags.account.ConsoleUser;
import com.elioo.flags.account.ConsoleUsers;
import com.elioo.flags.account.PasswordPolicy;
import com.elioo.flags.audit.AuditTrail;
import com.elioo.flags.config.FlagsServerProperties;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The account guards and our account pages (§6.2): the password policy, the lockout, the forced
 * change of a temporary password, disable (never delete) with its two refusals, the end of an
 * account's other sessions when its password changes, and the audit and log lines all of it leaves. Its context has a clock the test moves, so a lock can run out.
 */
@Import(AccountsIntegrationTest.MovableClockConfig.class)
@DisplayName("Account guards and pages")
class AccountsIntegrationTest extends AbstractFlagsServerTest {

    private static final String TEMPORARY = "temporary-pass-1";
    private static final String CHANGED = "changed-pass-2345";
    private static final String RESET = "reset-temporary-9";
    private static final String NEXT = "next-chosen-pass-6";
    private static final String EUROS = "€".repeat(30);
    private static final String PASSWORD_PAGE = "/account/password";
    private static final String USERS_PAGE = "/admin/users";
    private static final String LOGIN_ERROR = "/login?error";

    @Autowired
    private AccountService accounts;
    @Autowired
    private ConsoleUsers users;
    @Autowired
    private MovableClock clock;
    @Autowired
    private JsonMapper json;

    private final List<String> names = new ArrayList<>();
    private final List<UUID> disabledByTest = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        clock.reset();
        for (UUID id : disabledByTest) {
            ownerJdbc().sql("UPDATE flags.console_user SET enabled = true WHERE id = :id").param("id", id).update();
        }
        for (String name : names) {
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :n OR actor = :n").param("n", name).update();
            ownerJdbc().sql("DELETE FROM flags.console_user WHERE username = :n").param("n", name).update();
        }
    }

    @Test
    @DisplayName("a temporary password sends every page to /account/password until it is changed; then the console answers 200")
    void firstSignInMustChangePassword() {
        ConsoleUser user = newAccount("first");
        ConsoleSession session = ConsoleSession.anonymous(baseUrl());
        assertThat(session.location(session.submitSignIn(user.username(), TEMPORARY))).doesNotStartWith("/login");

        for (String page : List.of("/ff4j-console/", "/ff4j-console/features", USERS_PAGE, "/audit", "/")) {
            HttpResponse<String> answer = session.get(page);
            assertThat(answer.statusCode()).as(page).isEqualTo(302);
            assertThat(session.location(answer)).as(page).isEqualTo(PASSWORD_PAGE);
        }
        assertThat(session.get(PASSWORD_PAGE).statusCode()).isEqualTo(200);
        HttpResponse<String> create = session.postForm(USERS_PAGE, Map.of("username", "never-made", "password", CHANGED));
        assertThat(session.location(create)).isEqualTo(PASSWORD_PAGE);

        HttpResponse<String> wrongCurrent = changePassword(session, "not-the-current-1", CHANGED);
        assertThat(wrongCurrent.statusCode()).isEqualTo(400);
        assertThat(wrongCurrent.body()).contains("current password");
        HttpResponse<String> tooLong = changePassword(session, TEMPORARY, EUROS);
        assertThat(tooLong.statusCode()).isEqualTo(400);
        assertThat(tooLong.body()).contains("72 bytes");
        assertThat(row(user).mustChangePassword()).isTrue();

        HttpResponse<String> changed = changePassword(session, TEMPORARY, CHANGED);

        assertThat(changed.statusCode()).isEqualTo(302);
        assertThat(session.get("/ff4j-console/").statusCode()).isEqualTo(200);
        assertThat(row(user).mustChangePassword()).isFalse();
        assertThat(auditRows(user.username(), "PASSWORD_CHANGE")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("actor", user.username()).containsEntry("actor_type", "USER")
                        .containsEntry("target_type", "ACCOUNT"));
    }

    @Test
    @DisplayName("five failures lock the account for 15 minutes: the right password is refused until the clock moves on")
    void fiveFailuresLockFor15Minutes() {
        ConsoleUser user = newAccount("lock");
        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThat(failSignIn(user.username(), "wrong-password-" + attempt)).isEqualTo(LOGIN_ERROR);
        }
        assertThat(auditRows(user.username(), "SIGN_IN_FAILED")).hasSize(5);
        assertThat(auditRows(user.username(), "LOCKED")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("target_type", "SIGN_IN"));
        assertThat(row(user).lockedUntil())
                .isCloseTo(Instant.now(clock).plus(Duration.ofMinutes(15)), within(5, ChronoUnit.SECONDS));

        assertThat(failSignIn(user.username(), TEMPORARY)).as("the right password, while locked").isEqualTo(LOGIN_ERROR);
        List<Map<String, Object>> failed = auditRows(user.username(), "SIGN_IN_FAILED");
        assertThat(failed).hasSize(6);
        assertThat(json.readTree((String) failed.get(5).get("after")).at("/reason").asString()).isEqualTo("LOCKED");

        clock.move(Duration.ofMinutes(15).plusSeconds(1));

        ConsoleSession session = ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        assertThat(session.get("/ff4j-console/").statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("a success starts the failure count again: four failures, a success, four failures do not lock")
    void successResetsTheFailureCount() {
        ConsoleUser user = newAccount("reset-count");
        for (int attempt = 1; attempt <= 4; attempt++) {
            failSignIn(user.username(), "wrong-password-" + attempt);
        }
        assertThat(row(user).failedAttempts()).isEqualTo(4);

        ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        assertThat(row(user).failedAttempts()).isZero();
        for (int attempt = 1; attempt <= 4; attempt++) {
            failSignIn(user.username(), "wrong-again-" + attempt);
        }

        assertThat(row(user).failedAttempts()).isEqualTo(4);
        assertThat(row(user).lockedUntil()).isNull();
        assertThat(auditRows(user.username(), "LOCKED")).isEmpty();
        ConsoleSession.signIn(baseUrl(), user.username(), CHANGED);
    }

    @Test
    @DisplayName("sign-in, sign-out and a failure are audited; a failure's target is the name as typed, made safe")
    void signInAndSignOutAreAudited() {
        ConsoleUser user = newAccount("audited");
        ConsoleSession session = ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);

        HttpResponse<String> out = session.signOut();

        assertThat(session.location(out)).isEqualTo("/login?logout");
        assertThat(session.location(session.get("/ff4j-console/"))).endsWith("/login");
        assertThat(auditRows(user.username(), "SIGN_IN")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("actor", user.username()).containsEntry("actor_type", "USER")
                .containsEntry("target_type", "SIGN_IN"));
        assertThat(auditRows(user.username(), "SIGN_OUT")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("actor", user.username()).containsEntry("target_type", "SIGN_IN"));

        String ghost = "ghost-" + UUID.randomUUID().toString().substring(0, 8);
        String typed = ghost.toUpperCase(Locale.ROOT) + "\u0007" + "x".repeat(100);
        String expected = (ghost + "_" + "x".repeat(100)).substring(0, 64);
        names.add(expected);
        failSignIn(typed, "whatever-password-1");
        assertThat(auditRows(expected, "SIGN_IN_FAILED")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("actor", "system").containsEntry("target_type", "SIGN_IN"));
    }

    @Test
    @DisplayName("an account made on the users page must change its temporary password; its audit row holds no hash")
    void createdAccountMustChangeItsTemporaryPassword() {
        ConsoleSession admin = signInAsAdmin();
        String name = name("made");

        HttpResponse<String> created = admin.postForm(USERS_PAGE, Map.of("username", name, "password", TEMPORARY));

        assertThat(created.statusCode()).isEqualTo(302);
        assertThat(admin.location(created)).isEqualTo(USERS_PAGE);
        assertThat(admin.get(USERS_PAGE).body()).contains(name);
        assertThat(auditRows(name, "ACCOUNT_CREATE")).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor", ADMIN_USERNAME).containsEntry("target_type", "ACCOUNT");
            assertThat(row.toString()).doesNotContain("$2a$").doesNotContain(TEMPORARY);
        });
        assertThatThrownBy(() -> ConsoleSession.signIn(baseUrl(), name, TEMPORARY))
                .hasMessageContaining("must change its temporary password");
        ConsoleSession.signIn(baseUrl(), name, TEMPORARY, CHANGED);

        HttpResponse<String> duplicate = admin.postForm(USERS_PAGE, Map.of("username", name, "password", TEMPORARY));
        assertThat(duplicate.statusCode()).isEqualTo(400);
        assertThat(duplicate.body()).contains("already exists");
        String other = name("short");
        HttpResponse<String> weak = admin.postForm(USERS_PAGE, Map.of("username", other, "password", "a".repeat(11)));
        assertThat(weak.statusCode()).isEqualTo(400);
        assertThat(weak.body()).contains("12 characters");
        HttpResponse<String> badName = admin.postForm(USERS_PAGE, Map.of("username", "a b", "password", TEMPORARY));
        assertThat(badName.statusCode()).isEqualTo(400);
        assertThat(users.findByUsername(other)).isEmpty();
    }

    @Test
    @DisplayName("a disabled account cannot sign in, and its open session goes to /login on its next request")
    void disabledAccountCannotSignInAndItsSessionEnds() {
        ConsoleUser user = newAccount("disabled");
        ConsoleSession session = ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        ConsoleSession admin = signInAsAdmin();

        HttpResponse<String> disabled = admin.postForm(USERS_PAGE + "/" + user.id() + "/disable", Map.of());

        assertThat(admin.location(disabled)).isEqualTo(USERS_PAGE);
        assertThat(row(user).enabled()).isFalse();
        HttpResponse<String> next = session.get("/ff4j-console/");
        assertThat(next.statusCode()).isEqualTo(302);
        assertThat(session.location(next)).isEqualTo("/login");
        assertThat(session.location(session.get("/ff4j-console/"))).as("the session has ended").endsWith("/login");
        assertThat(failSignIn(user.username(), CHANGED)).isEqualTo(LOGIN_ERROR);
        List<Map<String, Object>> failed = auditRows(user.username(), "SIGN_IN_FAILED");
        assertThat(json.readTree((String) failed.getLast().get("after")).at("/reason").asString()).isEqualTo("DISABLED");
        assertThat(auditRows(user.username(), "ACCOUNT_DISABLE")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("actor", ADMIN_USERNAME));

        admin.postForm(USERS_PAGE + "/" + user.id() + "/enable", Map.of());

        assertThat(row(user).enabled()).isTrue();
        assertThat(auditRows(user.username(), "ACCOUNT_ENABLE")).hasSize(1);
        ConsoleSession.signIn(baseUrl(), user.username(), CHANGED);
    }

    @Test
    @DisplayName("a password change signs out the account's other sessions; the session that made it stays signed in")
    void passwordChangeEndsTheOtherSessions() {
        ConsoleUser user = newAccount("change");
        ConsoleSession mine = ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        ConsoleSession other = ConsoleSession.signIn(baseUrl(), user.username(), CHANGED);
        assertThat(other.get("/ff4j-console/").statusCode()).isEqualTo(200);

        mine.get(PASSWORD_PAGE);
        HttpResponse<String> changed = changePassword(mine, CHANGED, NEXT);

        assertThat(changed.statusCode()).isEqualTo(302);
        assertThat(mine.get("/ff4j-console/").statusCode()).as("the session that changed it").isEqualTo(200);
        HttpResponse<String> next = other.get("/ff4j-console/");
        assertThat(next.statusCode()).isEqualTo(302);
        assertThat(other.location(next)).isEqualTo("/login");
        assertThat(other.location(other.get("/ff4j-console/"))).as("the session has ended").endsWith("/login");
        assertThat(ConsoleSession.signIn(baseUrl(), user.username(), NEXT).get("/ff4j-console/").statusCode())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("a reset, and a disable undone before the next request, both sign the account's sessions out")
    void resetAndDisableEndTheSessions() {
        ConsoleUser user = newAccount("reset-out");
        ConsoleSession reset = ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        ConsoleSession admin = signInAsAdmin();

        admin.postForm(USERS_PAGE + "/" + user.id() + "/reset-password", Map.of("password", RESET));

        HttpResponse<String> afterReset = reset.get("/ff4j-console/");
        assertThat(afterReset.statusCode()).isEqualTo(302);
        assertThat(reset.location(afterReset)).as("signed out, not sent to change a password it no longer knows")
                .isEqualTo("/login");

        ConsoleSession idle = ConsoleSession.signIn(baseUrl(), user.username(), RESET, CHANGED);
        admin.postForm(USERS_PAGE + "/" + user.id() + "/disable", Map.of());
        admin.postForm(USERS_PAGE + "/" + user.id() + "/enable", Map.of());
        assertThat(row(user).enabled()).isTrue();

        HttpResponse<String> afterEnable = idle.get("/ff4j-console/");
        assertThat(afterEnable.statusCode()).isEqualTo(302);
        assertThat(idle.location(afterEnable)).isEqualTo("/login");
        assertThat(ConsoleSession.signIn(baseUrl(), user.username(), CHANGED).get("/ff4j-console/").statusCode())
                .as("the account itself signs in again").isEqualTo(200);
    }

    @Test
    @DisplayName("nobody can disable their own account: refused on the page, the row unchanged")
    void cannotDisableOwnAccount() {
        ConsoleSession admin = signInAsAdmin();
        ConsoleUser self = users.findByUsername(ADMIN_USERNAME).orElseThrow();

        HttpResponse<String> answer = admin.postForm(USERS_PAGE + "/" + self.id() + "/disable", Map.of());

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(answer.body()).contains("You cannot disable your own account");
        assertThat(users.findByUsername(ADMIN_USERNAME).orElseThrow().enabled()).isTrue();
        assertThat(auditRows(ADMIN_USERNAME, "ACCOUNT_DISABLE")).isEmpty();
    }

    @Test
    @DisplayName("the last enabled account cannot be disabled, even by two people disabling each other at once")
    void lastEnabledAccountCannotBeDisabled() throws Exception {
        ConsoleUser first = newAccount("last-a");
        ConsoleUser second = newAccount("last-b");
        ConsoleSession firstSession = ConsoleSession.signIn(baseUrl(), first.username(), TEMPORARY, CHANGED);
        ConsoleSession secondSession = ConsoleSession.signIn(baseUrl(), second.username(), TEMPORARY, CHANGED);
        disabledByTest.addAll(ownerJdbc().sql("""
                UPDATE flags.console_user SET enabled = false WHERE enabled AND id NOT IN (:a, :b) RETURNING id""")
                .param("a", first.id()).param("b", second.id()).query(UUID.class).list());

        // Hold both rows, so both requests pass the session check and then wait inside the service together.
        List<HttpResponse<String>> answers;
        try (Connection holder = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "flags_owner", "flags_owner")) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.execute("SELECT id FROM flags.console_user WHERE enabled FOR UPDATE");
            }
            CompletableFuture<HttpResponse<String>> firstDisables = CompletableFuture.supplyAsync(
                    () -> firstSession.postForm(USERS_PAGE + "/" + second.id() + "/disable", Map.of()));
            CompletableFuture<HttpResponse<String>> secondDisables = CompletableFuture.supplyAsync(
                    () -> secondSession.postForm(USERS_PAGE + "/" + first.id() + "/disable", Map.of()));
            awaitWaitingLocks(2);
            holder.commit();
            answers = List.of(firstDisables.get(30, TimeUnit.SECONDS), secondDisables.get(30, TimeUnit.SECONDS));
        }

        assertThat(answers).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(302, 400);
        assertThat(answers).filteredOn(answer -> answer.statusCode() == 400).singleElement()
                .satisfies(answer -> assertThat(answer.body()).contains("last enabled account"));
        ConsoleUser kept = row(first).enabled() ? row(first) : row(second);
        assertThat(List.of(row(first).enabled(), row(second).enabled())).containsExactlyInAnyOrder(true, false);

        assertThatThrownBy(() -> accounts.disable(kept.id(), "someone-else"))
                .isInstanceOf(AccountService.Refused.class)
                .hasMessageContaining("last enabled account");
        assertThat(row(kept).enabled()).isTrue();
    }

    @Test
    @DisplayName("a reset password is temporary again and unlocks the account")
    void resetPasswordForcesAChangeAndUnlocks() {
        ConsoleUser user = newAccount("reset");
        ConsoleSession.signIn(baseUrl(), user.username(), TEMPORARY, CHANGED);
        for (int attempt = 1; attempt <= 5; attempt++) {
            failSignIn(user.username(), "wrong-password-" + attempt);
        }
        assertThat(row(user).lockedUntil()).isNotNull();
        ConsoleSession admin = signInAsAdmin();

        HttpResponse<String> tooLong = admin.postForm(USERS_PAGE + "/" + user.id() + "/reset-password",
                Map.of("password", EUROS));
        assertThat(tooLong.statusCode()).isEqualTo(400);
        assertThat(tooLong.body()).contains("72 bytes");
        HttpResponse<String> reset = admin.postForm(USERS_PAGE + "/" + user.id() + "/reset-password",
                Map.of("password", RESET));

        assertThat(admin.location(reset)).isEqualTo(USERS_PAGE);
        ConsoleUser after = row(user);
        assertThat(after.mustChangePassword()).isTrue();
        assertThat(after.lockedUntil()).isNull();
        assertThat(after.failedAttempts()).isZero();
        assertThat(auditRows(user.username(), "PASSWORD_RESET")).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor", ADMIN_USERNAME);
            assertThat(row.toString()).doesNotContain("$2a$").doesNotContain(RESET);
        });
        assertThatThrownBy(() -> ConsoleSession.signIn(baseUrl(), user.username(), RESET))
                .hasMessageContaining("must change its temporary password");
        ConsoleSession.signIn(baseUrl(), user.username(), RESET, "after-reset-pass-1");
    }

    @Test
    @DisplayName("accounts are never deleted: there is no delete path, and the row count stays")
    void accountsAreNeverDeleted() {
        ConsoleUser user = newAccount("kept");
        ConsoleSession admin = signInAsAdmin();
        long before = users.count();

        HttpResponse<String> answer = admin.postForm(USERS_PAGE + "/" + user.id() + "/delete", Map.of());

        assertThat(answer.statusCode()).isIn(404, 405);
        assertThat(users.count()).isEqualTo(before);
        assertThat(users.findByUsername(user.username())).isPresent();
    }

    @Test
    @DisplayName("a bootstrap password the policy refuses (11 characters) refuses startup, without showing it")
    void bootstrapPasswordMustPassThePolicy() {
        String shortPassword = "eleven-char";
        ConsoleUsers empty = mock(ConsoleUsers.class);
        when(empty.count()).thenReturn(0L);
        FlagsServerProperties properties = new FlagsServerProperties(List.of("a".repeat(40)), List.of("b".repeat(40)),
                new FlagsServerProperties.BootstrapAdmin("admin", shortPassword), Duration.ofDays(30));

        new ApplicationContextRunner()
                .withBean(ConsoleUsers.class, () -> empty)
                .withBean(PasswordEncoder.class, () -> mock(PasswordEncoder.class))
                .withBean(AuditTrail.class, () -> mock(AuditTrail.class))
                .withBean(Clock.class, Clock::systemUTC)
                .withBean(PasswordPolicy.class)
                .withBean(AccountService.class)
                .withBean(FlagsServerProperties.class, () -> properties)
                .withBean(BootstrapAdmin.class)
                .run(context -> assertThatThrownBy(() -> context.getBean(BootstrapAdmin.class)
                        .run(new DefaultApplicationArguments()))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("12 characters")
                        .hasMessageContaining("FLAGS_BOOTSTRAP_ADMIN_PASSWORD")
                        .hasMessageNotContaining(shortPassword));
    }

    @Test
    @DisplayName("a console request's JSON log line carries consoleUser=admin and never userId")
    void consoleUserOnLogLinesNeverUserId() {
        List<ILoggingEvent> events = capture(() -> {
            ConsoleSession admin = signInAsAdmin();
            admin.postForm(USERS_PAGE, Map.of("username", name("logged"), "password", TEMPORARY));
        });
        @SuppressWarnings("unchecked")
        OutputStreamAppender<ILoggingEvent> jsonAppender = (OutputStreamAppender<ILoggingEvent>) root().getAppender("Json");

        List<JsonNode> lines = events.stream()
                .map(event -> json.readTree(new String(jsonAppender.getEncoder().encode(event), StandardCharsets.UTF_8)))
                .toList();

        assertThat(lines).anySatisfy(line -> assertThat(line.path("consoleUser").asString()).isEqualTo(ADMIN_USERNAME));
        assertThat(lines).allSatisfy(line -> assertThat(line.has("userId")).as(line.toString()).isFalse());
        // The response line is logged after the security chain returned: the key is gone by then.
        assertThat(events).filteredOn(event -> event.getFormattedMessage().startsWith("Response sent"))
                .isNotEmpty()
                .allSatisfy(event -> assertThat(event.getMDCPropertyMap()).doesNotContainKey("consoleUser"));
    }

    @Test
    @DisplayName("no password and no hash reaches a log line or an audit row")
    void passwordsAndHashesNeverLogged() {
        String name = name("secret");
        List<ILoggingEvent> events = capture(() -> {
            ConsoleSession admin = signInAsAdmin();
            admin.postForm(USERS_PAGE, Map.of("username", name, "password", TEMPORARY));
            admin.postForm(USERS_PAGE, Map.of("username", name("weak"), "password", EUROS));
            failSignIn(name, "a-wrong-password-1");
            ConsoleSession.signIn(baseUrl(), name, TEMPORARY, CHANGED);
            UUID id = users.findByUsername(name).orElseThrow().id();
            admin.postForm(USERS_PAGE + "/" + id + "/reset-password", Map.of("password", RESET));
        });
        String hash = users.findByUsername(name).orElseThrow().passwordHash();

        List<String> lines = events.stream().map(AccountsIntegrationTest::text).toList();
        assertThat(lines).isNotEmpty();
        List<String> audit = ownerJdbc().sql("SELECT CAST(row_to_json(e) AS text) FROM flags.audit_event e WHERE target = :n OR actor = :n")
                .param("n", name).query(String.class).list();
        assertThat(audit).isNotEmpty();
        for (String secret : List.of(ADMIN_PASSWORD, ADMIN_NEW_PASSWORD, TEMPORARY, CHANGED, RESET, EUROS,
                "a-wrong-password-1", "$2a$", hash)) {
            assertThat(lines).as("log lines").noneMatch(line -> line.contains(secret));
            assertThat(audit).as("audit rows").noneMatch(row -> row.contains(secret));
        }
    }

    // --- helpers -----------------------------------------------------------------------------

    private String name(String prefix) {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        names.add(name);
        return name;
    }

    private ConsoleUser newAccount(String prefix) {
        return accounts.create(name(prefix), TEMPORARY);
    }

    private ConsoleUser row(ConsoleUser user) {
        return users.findByUsername(user.username()).orElseThrow();
    }

    /** Signs in with a password the server should refuse; returns where it sent the browser. */
    private String failSignIn(String user, String password) {
        ConsoleSession session = ConsoleSession.anonymous(baseUrl());
        return session.location(session.submitSignIn(user, password));
    }

    private static HttpResponse<String> changePassword(ConsoleSession session, String current, String next) {
        return session.postForm(PASSWORD_PAGE, Map.of("current", current, "password", next, "confirm", next));
    }

    private List<Map<String, Object>> auditRows(String target, String action) {
        return ownerJdbc().sql("""
                SELECT actor, actor_type, action, target_type, target, before::text AS before, after::text AS after
                FROM flags.audit_event WHERE target = :t AND action = :a ORDER BY at, id""")
                .param("t", target).param("a", action).query().listOfRows();
    }

    /** Waits until this many statements wait for a row lock (at most 10 s). */
    private static void awaitWaitingLocks(int count) throws InterruptedException {
        for (int tries = 0; tries < 200; tries++) {
            long waiting = ownerJdbc().sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single();
            if (waiting >= count) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new IllegalStateException("the two requests never waited for the row lock");
    }

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    }

    /** The events logged while {@code work} ran, their MDC fixed as it was on the logging thread. */
    private static List<ILoggingEvent> capture(Runnable work) {
        ListAppender<ILoggingEvent> captured = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        captured.start();
        root().addAppender(captured);
        try {
            work.run();
        } finally {
            root().detachAppender(captured);
        }
        return new ArrayList<>(captured.list);
    }

    private static String text(ILoggingEvent event) {
        return event.getFormattedMessage() + " " + event.getMDCPropertyMap()
                + (event.getThrowableProxy() == null ? "" : " " + ThrowableProxyUtil.asString(event.getThrowableProxy()));
    }

    /** A clock the test moves forward; every bean that asks for a {@link Clock} gets it. */
    static final class MovableClock extends Clock {

        private volatile Duration offset = Duration.ZERO;

        void move(Duration by) {
            offset = offset.plus(by);
        }

        void reset() {
            offset = Duration.ZERO;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Clock.systemUTC().instant().plus(offset);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MovableClockConfig {

        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock();
        }
    }
}
