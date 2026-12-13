package com.elioo.audit.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.adapter.in.messaging.TenantCommandListener;
import com.elioo.audit.chain.ChainVerifier;
import com.elioo.audit.chain.VerificationReport;
import com.elioo.audit.chain.VerificationReport.Problem;
import com.elioo.audit.chain.VerificationReport.Removal;
import com.elioo.audit.chain.VerificationReport.StreamResult;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.TenantSignInCheck;
import com.elioo.audit.core.messaging.ResultSender;
import com.elioo.audit.digest.DigestJob;
import com.elioo.audit.store.QuarantineStore;
import com.elioo.audit.store.QuarantinedRecord;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The registry's {@code remove-audit} command, end to end (T§5.7, R4, R7): commands in through a broker, the tenant's
 * streams gone whole, the removed heads recorded, the result on the result topic and verification still intact.
 */
@DisplayName("Tenant removal")
class TenantRemovalIntegrationTest {

    private static final String APPOINTMENT = "appointment.audit.v1";
    private static final String ACTIVITY = "gateway.activity.v1";
    private static final String COMMANDS = "platform.tenant-command.v1";
    private static final String RESULTS = "platform.tenant-command-result.v1";
    private static final String ACME_STREAM = "acme/appointment.audit.v1:0";
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static ConfigurableApplicationContext context;
    private static KafkaProducer<byte[], byte[]> producer;
    private static KafkaConsumer<String, String> results;
    private static Admin admin;
    private static Path digests;
    private static Schema resultSchema;

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
        admin.createTopics(List.of(new NewTopic(APPOINTMENT, 1, (short) 1), new NewTopic(ACTIVITY, 1, (short) 1),
                new NewTopic(COMMANDS, 1, (short) 1), new NewTopic(RESULTS, 1, (short) 1)))
                .all().get(30, TimeUnit.SECONDS);
        producer = new KafkaProducer<>(Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all"), new ByteArraySerializer(), new ByteArraySerializer());
        Properties consumer = new Properties();
        consumer.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        consumer.put(ConsumerConfig.GROUP_ID_CONFIG, "test-results-" + UUID.randomUUID());
        consumer.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        results = new KafkaConsumer<>(consumer, new StringDeserializer(), new StringDeserializer());
        results.subscribe(List.of(RESULTS));
        digests = Files.createTempDirectory("audit-removal-digests");
        try (InputStream in = TenantRemovalIntegrationTest.class
                .getResourceAsStream("/tenancy/platform.tenant-command-result.v1.schema.json")) {
            resultSchema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        context = AuditApplication.start(
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--AUDIT_DIGEST_DESTINATION=" + digests.toUri(),
                "--AUDIT_DIGEST_KEY=" + AuditDatabase.DIGEST_KEY,
                "--MESSAGING_ENABLED=true",
                "--AUDIT_TOPICS=" + APPOINTMENT,
                "--AUDIT_TENANCY_ENABLED=true",
                "--AUDIT_TENANT_ISSUER_BASE_URI=http://localhost:8080/realms/",
                "--AUDIT_TENANT_EXPORT_DESTINATION=" + Files.createTempDirectory("audit-exports").toUri(),
                "--KAFKA_BOOTSTRAP_SERVERS=" + KAFKA.getBootstrapServers());
    }

    @AfterAll
    static void stop() throws Exception {
        if (context != null) {
            context.close();
        }
        if (producer != null) {
            producer.close();
        }
        if (results != null) {
            results.close();
        }
        if (admin != null) {
            admin.close();
        }
        KAFKA.stop();
        clearAsOwner();
    }

    @BeforeEach
    void seed() throws Exception {
        clearAsOwner();
        // acme: 3 events, 1 activity record, 1 quarantined record and an anchor; beta: 2 events and 1 activity record.
        for (int i = 0; i < 3; i++) {
            send(APPOINTMENT, "acme", event());
        }
        send(APPOINTMENT, "beta", event());
        send(APPOINTMENT, "beta", event());
        send(ACTIVITY, "acme", activity());
        send(ACTIVITY, "beta", activity());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event") == 5
                && count("SELECT count(*) FROM audit.activity_record") == 2);
        asOwner("INSERT INTO audit.audit_quarantine (id, topic, partition, record_offset, error_class, quarantined_at,"
                + " tenant_id) VALUES (gen_random_uuid(), '" + APPOINTMENT + "', 0, 99, 'x.Failure', now(), 'acme')");
        asOwner("INSERT INTO audit.chain_anchor (stream, seq, hash, anchored_at) VALUES ('" + ACME_STREAM
                + "', 1, '" + "a".repeat(64) + "', now())");
    }

    private static void clearAsOwner() throws SQLException, IOException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            statement.executeUpdate("TRUNCATE audit.audit_event, audit.audit_dedupe, audit.stream_head,"
                    + " audit.chain_anchor, audit.audit_quarantine, audit.activity_record, audit.tenant_removal");
        }
        try (Stream<Path> files = Files.list(digests)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
    }

    @Test
    @DisplayName("a remove-audit command deletes the tenant's streams whole: no acme row is left in any table, beta is"
            + " untouched, verifyAll is intact before the next digest")
    void removeAuditCommandDeletesTheTenantsStreamsWhole() throws Exception {
        UUID command = command("remove-audit", "acme");
        awaitResult(command);

        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme' OR stream LIKE 'acme/%'"))
                .isZero();
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'acme'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'acme'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.chain_anchor WHERE stream LIKE 'acme/%'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream LIKE 'acme/%'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'beta'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'beta'")).isEqualTo(1);
        assertThat(count("SELECT last_seq FROM audit.stream_head WHERE stream = 'beta/appointment.audit.v1:0'"))
                .isEqualTo(2);
        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();
        assertThat(report.intact()).as(report.toString()).isTrue();
    }

    @Test
    @DisplayName("the removal is recorded: tenant_removal rows with the removed heads, and a console row"
            + " TENANT_STREAMS_REMOVED holding each head as <seq>:<hash>, the command id and the database login")
    void removalIsRecordedWithTheRemovedHeads() throws Exception {
        String hash = text("SELECT last_hash FROM audit.stream_head WHERE stream = '" + ACME_STREAM + "'");
        UUID command = command("remove-audit", "acme");
        awaitResult(command);

        assertThat(text("SELECT tenant_id || '|' || stream || '|' || last_seq || '|' || last_hash || '|' || command_id"
                + " FROM audit.tenant_removal")).isEqualTo("acme|" + ACME_STREAM + "|3|" + hash + "|" + command);
        assertThat(text("SELECT changes->'query'->'after'->>'head:" + ACME_STREAM + "' FROM audit.audit_event"
                + " WHERE stream = 'console' AND action = 'TENANT_STREAMS_REMOVED'")).isEqualTo("3:" + hash);
        assertThat(text("SELECT changes->'query'->'after'->>'tenant' || '|' || (changes->'query'->'after'->>'commandId')"
                + " || '|' || actor || '|' || actor_type FROM audit.audit_event"
                + " WHERE stream = 'console' AND action = 'TENANT_STREAMS_REMOVED'"))
                .isEqualTo("acme|" + command + "|db:" + AuditDatabase.RUNTIME + "|SYSTEM");
    }

    @Test
    @DisplayName("a direct call of the function with the runtime user's login, past the service, writes its console row"
            + " in the same transaction; the row chains between the console's own rows and verifies")
    void directCallIsRecordedInTheConsoleStream() throws Exception {
        ConsoleAuditor auditor = context.getBean(ConsoleAuditor.class);
        auditor.record(ConsoleAuditor.Action.VERIFY, "auditor-before", List.of(), null, Map.of("scope", "all"));
        UUID command = UUID.randomUUID();
        try (Connection runtime = AuditDatabase.asRuntime()) {
            runtime.setAutoCommit(false);
            try (PreparedStatement statement = runtime.prepareStatement(
                    "SELECT * FROM audit.remove_tenant_streams('acme', ?)")) {
                statement.setObject(1, command);
                statement.executeQuery().close();
            }
            // Rolled back, the removal and its row go together: nothing is left of either.
            runtime.rollback();
            assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = 'console'"
                    + " AND action = 'TENANT_STREAMS_REMOVED'")).isZero();
            assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'")).isEqualTo(3);
            try (PreparedStatement statement = runtime.prepareStatement(
                    "SELECT * FROM audit.remove_tenant_streams('acme', ?)")) {
                statement.setObject(1, command);
                statement.executeQuery().close();
            }
            runtime.commit();
        }
        auditor.record(ConsoleAuditor.Action.VERIFY, "auditor-after", List.of(), null, Map.of("scope", "all"));

        assertThat(text("SELECT string_agg(action || '|' || actor, ',' ORDER BY seq) FROM audit.audit_event"
                + " WHERE stream = 'console'"))
                .isEqualTo("VERIFY|auditor-before,TENANT_STREAMS_REMOVED|db:" + AuditDatabase.RUNTIME
                        + ",VERIFY|auditor-after");
        assertThat(text("SELECT changes->'query'->'after'->>'commandId' FROM audit.audit_event"
                + " WHERE stream = 'console' AND action = 'TENANT_STREAMS_REMOVED'")).isEqualTo(command.toString());
        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();
        assertThat(report.intact()).as(report.toString()).isTrue();
        assertThat(report.streams()).contains(new StreamResult("console", 3, null, null));
    }

    @Test
    @DisplayName("a tenant's console stream leaves with the tenant: remove-audit deletes <slug>/console whole and records"
            + " its head; verifyAll is intact with several tenants' console streams, before the removal and after it")
    void tenantConsoleStreamLeavesWithTheTenant() throws Exception {
        ConsoleAuditor auditor = context.getBean(ConsoleAuditor.class);
        auditor.record(ConsoleAuditor.Action.SEARCH, "acme", "acme-auditor", List.of("auditor"), UUID.randomUUID(),
                Map.of("clientIp", "203.0.113.7"));
        auditor.record(ConsoleAuditor.Action.VERIFY, "acme", "acme-auditor", List.of("auditor"), null,
                Map.of("scope", "tenant"));
        auditor.record(ConsoleAuditor.Action.SEARCH, "beta", "beta-auditor", List.of("auditor"), null, Map.of());
        auditor.record(ConsoleAuditor.Action.VERIFY, "platform-auditor", List.of(), null, Map.of("scope", "all"));
        ChainVerifier verifier = context.getBean(ChainVerifier.class);
        VerificationReport before = verifier.verifyAll();
        assertThat(before.intact()).as(before.toString()).isTrue();
        assertThat(before.streams()).contains(new StreamResult("acme/console", 2, null, null),
                new StreamResult("beta/console", 1, null, null), new StreamResult("console", 1, null, null));
        String head = text("SELECT last_seq || ':' || last_hash FROM audit.stream_head WHERE stream = 'acme/console'");

        awaitResult(command("remove-audit", "acme"));

        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream = 'acme/console'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream = 'acme/console'")).isZero();
        assertThat(text("SELECT last_seq || ':' || last_hash FROM audit.tenant_removal WHERE stream = 'acme/console'"))
                .isEqualTo(head);
        assertThat(text("SELECT changes->'query'->'after'->>'head:acme/console' FROM audit.audit_event"
                + " WHERE stream = 'console' AND action = 'TENANT_STREAMS_REMOVED'")).isEqualTo(head);
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE changes::text LIKE '%203.0.113.7%'")).isZero();
        VerificationReport after = verifier.verifyAll();
        assertThat(after.intact()).as(after.toString()).isTrue();
        assertThat(after.streams()).contains(new StreamResult("beta/console", 1, null, null),
                new StreamResult("console", 2, null, null));
        assertThat(after.streams()).anyMatch(stream -> stream.stream().equals("acme/console") && stream.removed());
    }

    @Test
    @DisplayName("a console action about a removed tenant is refused: a search is 403 with the refused page, a sign-in"
            + " fails, nothing is written for the tenant, and each refusal is one row in console naming the tenant, the"
            + " action and the reason, never the query; verifyAll stays intact")
    void consoleActionAboutARemovedTenantIsRefused() throws Exception {
        awaitResult(command("remove-audit", "acme"));
        MockMvc mvc = mvc();
        String auditor = "late-" + UUID.randomUUID();
        UUID subject = UUID.randomUUID();

        MvcResult search = mvc.perform(get("/audit").param("subjectId", subject.toString())
                .with(oidcLogin().idToken(token -> token.subject(auditor).claim("tenant_id", "acme"))
                        .authorities(new SimpleGrantedAuthority("ROLE_AUDITOR")))).andReturn();
        OidcIdToken idToken = OidcIdToken.withTokenValue("token").subject(auditor).claim("tenant_id", "acme").build();
        GrantedAuthority role = new SimpleGrantedAuthority("ROLE_AUDITOR");
        assertThatThrownBy(() -> context.publishEvent(new AuthenticationSuccessEvent(new OAuth2AuthenticationToken(
                new DefaultOidcUser(List.of(role), idToken), List.of(role), "keycloak"))))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        e -> assertThat(e.getError().getErrorCode()).isEqualTo("tenant_removed"));

        assertThat(search.getResponse().getStatus()).isEqualTo(403);
        assertThat(search.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("You are signed in")
                .contains("has been recorded");
        assertNothingOfAcme();
        assertThat(consoleRefusals(auditor)).isEqualTo("ACCESS_REFUSED|-|acme|SEARCH|a removed tenant|3,"
                + "SIGN_IN_REFUSED|-|acme|SIGN_IN|a removed tenant|3");
        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();
        assertThat(report.intact()).as(report.toString()).isTrue();
    }

    @Test
    @DisplayName("a sign-in on a removed tenant's realm whose ID token names another tenant fails as tenant_mismatch,"
            + " never reaches the user service, writes nothing for the tenant, and is one refusal row in console")
    void mismatchedSignInOnARemovedTenantsRealmIsRefused() throws Exception {
        awaitResult(command("remove-audit", "acme"));
        String subject = "late-" + UUID.randomUUID();
        TenantSignInCheck check = new TenantSignInCheck(request -> {
            throw new AssertionError("a refused sign-in never reaches the user service");
        }, context.getBean(ConsoleAuditor.class));

        assertThatThrownBy(() -> check.loadUser(signIn("tenant-acme", subject, "beta")))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        e -> assertThat(e.getError().getErrorCode()).isEqualTo("tenant_mismatch"));

        assertNothingOfAcme();
        assertThat(consoleRefusals(subject)).isEqualTo("SIGN_IN_REFUSED|-|acme|SIGN_IN_REFUSED|a removed tenant|3");
    }

    @Test
    @DisplayName("a removed tenant's auditor refused a platform page gets 403 and the refused page; nothing is written for"
            + " the tenant, and the refusal is one row in console")
    void removedTenantsUserIsRefusedAPlatformPage() throws Exception {
        awaitResult(command("remove-audit", "acme"));
        String auditor = "late-" + UUID.randomUUID();

        MvcResult digests = mvc().perform(get("/digests").with(acmeLogin(auditor, "ROLE_AUDITOR"))).andReturn();

        assertThat(digests.getResponse().getStatus()).isEqualTo(403);
        assertThat(digests.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("you may not read these rows").contains("has been recorded");
        assertNothingOfAcme();
        assertThat(consoleRefusals(auditor)).isEqualTo("ACCESS_REFUSED|-|acme|ACCESS_REFUSED|a removed tenant|3");
    }

    @Test
    @DisplayName("a removed tenant's user without the auditor role gets 403 and the not-an-auditor page; nothing is"
            + " written for the tenant, and the refusal is one row in console")
    void removedTenantsUserWithoutTheAuditorRoleIsRefused() throws Exception {
        awaitResult(command("remove-audit", "acme"));
        String user = "late-" + UUID.randomUUID();

        MvcResult audit = mvc().perform(get("/audit").with(acmeLogin(user, "ROLE_USER"))).andReturn();

        assertThat(audit.getResponse().getStatus()).isEqualTo(403);
        assertThat(audit.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("not an auditor")
                .contains("has been recorded");
        assertNothingOfAcme();
        assertThat(consoleRefusals(user)).isEqualTo("SIGN_IN_REFUSED|-|acme|SIGN_IN_REFUSED|a removed tenant|3");
    }

    @Test
    @DisplayName("a console request about a tenant whose lock is held (as by a long removal) waits at most 5 s, then"
            + " answers 503 with nothing written; the tenant's ingest waits for the lock as long as it is held")
    void consoleWaitOnATenantsLockIsBounded() throws Exception {
        String auditor = "wait-" + UUID.randomUUID();
        MvcResult search;
        Duration waited;
        try (Connection holder = AuditDatabase.asRuntime()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(hashtext('audit-tenant:acme'))");
            }
            send(APPOINTMENT, "acme", event());
            long started = System.nanoTime();
            search = mvc().perform(get("/audit").with(acmeLogin(auditor, "ROLE_AUDITOR"))).andReturn();
            waited = Duration.ofNanos(System.nanoTime() - started);
            assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'")).isEqualTo(3);
            holder.rollback();
        }

        assertThat(search.getResponse().getStatus()).isEqualTo(503);
        assertThat(search.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("unavailable");
        assertThat(waited).isBetween(Duration.ofMillis(4500), Duration.ofSeconds(30));
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE actor = '" + auditor + "'")).isZero();
        // The ingest's append waited the whole time, past the console's 5 s, and is stored once the lock is free.
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'") == 4);
    }

    private static MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
    }

    /** A user of acme's realm, signed in with {@code role}. */
    private static RequestPostProcessor acmeLogin(String subject, String role) {
        return oidcLogin().idToken(token -> token.subject(subject).claim("tenant_id", "acme"))
                .authorities(new SimpleGrantedAuthority(role));
    }

    /** A sign-in on {@code registrationId} whose ID token names {@code tenantClaim}. */
    private static OidcUserRequest signIn(String registrationId, String subject, String tenantClaim) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(registrationId)
                .clientId("audit").authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://localhost/login/oauth2/code/" + registrationId)
                .authorizationUri("http://idp.invalid/auth").tokenUri("http://idp.invalid/token").build();
        OidcIdToken idToken = new OidcIdToken("id-token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("sub", subject, "tenant_id", tenantClaim));
        OAuth2AccessToken accessToken = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access",
                Instant.now(), Instant.now().plusSeconds(300));
        return new OidcUserRequest(registration, accessToken, idToken);
    }

    /** No row, stream or head of acme is left anywhere: what a refused action about the removed tenant writes. */
    private static void assertNothingOfAcme() throws SQLException {
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE stream LIKE 'acme/%' OR tenant_id = 'acme'"))
                .isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream LIKE 'acme/%'")).isZero();
    }

    /**
     * {@code action|subject|tenant|refused action|reason|key count} of each of {@code actor}'s rows in {@code console},
     * in order: a refusal about a removed tenant names those three keys only.
     */
    private static String consoleRefusals(String actor) throws SQLException {
        return text("SELECT string_agg(action || '|' || coalesce(subject_id::text, '-') || '|'"
                + " || (changes->'query'->'after'->>'tenant') || '|' || (changes->'query'->'after'->>'action') || '|'"
                + " || (changes->'query'->'after'->>'reason') || '|' || (SELECT count(*) FROM jsonb_object_keys("
                + "changes->'query'->'after')), ',' ORDER BY seq) FROM audit.audit_event"
                + " WHERE stream = 'console' AND actor = '" + actor + "'");
    }

    @Test
    @DisplayName("a digest signed before the removal names the acme stream, and verification finds no problem: the"
            + " stream is reported removed by the command, 0 rows, never intact")
    void verifyAfterRemovalWithAnOlderDigestIsIntact() throws Exception {
        context.getBean(DigestJob.class).run();
        assertThat(digestNames()).as("a digest signed before the removal").hasSize(1);
        UUID command = command("remove-audit", "acme");
        awaitResult(command);
        Instant removedAt = Instant.parse(text("SELECT to_char(removed_at AT TIME ZONE 'UTC',"
                + " 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM audit.tenant_removal"));
        StreamResult removed = new StreamResult(ACME_STREAM, 0, null, null, new Removal(command, removedAt));

        VerificationReport all = context.getBean(ChainVerifier.class).verifyAll();
        VerificationReport acme = context.getBean(ChainVerifier.class).verifyTenant("acme");

        assertThat(all.intact()).as("no problem: " + all).isTrue();
        assertThat(all.streams()).contains(removed);
        assertThat(acme.streams()).containsExactly(removed);
        assertThat(removed.intact()).as("a removed stream is never intact").isFalse();
        assertThat(removed.verdict()).isEqualTo("removed by command " + command + " at " + removedAt);
    }

    @Test
    @DisplayName("a digest head beyond the removed head is REMOVED_HEAD_MISMATCH, at the digest's seq")
    void digestHeadBeyondTheRemovedHeadIsReported() throws Exception {
        context.getBean(DigestJob.class).run();
        awaitResult(command("remove-audit", "acme"));
        asOwner("UPDATE audit.tenant_removal SET last_seq = 2 WHERE stream = '" + ACME_STREAM + "'");

        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();

        assertThat(report.intact()).isFalse();
        assertThat(report.streams()).contains(new StreamResult(ACME_STREAM, 0, 3L, Problem.REMOVED_HEAD_MISMATCH));
    }

    @Test
    @DisplayName("a digest head at the removed seq with another hash is REMOVED_HEAD_MISMATCH")
    void digestHeadWithAnotherHashIsReported() throws Exception {
        context.getBean(DigestJob.class).run();
        awaitResult(command("remove-audit", "acme"));
        asOwner("UPDATE audit.tenant_removal SET last_hash = '" + "b".repeat(64) + "' WHERE stream = '" + ACME_STREAM
                + "'");

        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();

        assertThat(report.streams()).contains(new StreamResult(ACME_STREAM, 0, 3L, Problem.REMOVED_HEAD_MISMATCH));
    }

    @Test
    @DisplayName("without a removal record, a digest naming a stream that is gone is still DIGEST_MISMATCH")
    void streamGoneWithoutARecordIsStillReported() throws Exception {
        context.getBean(DigestJob.class).run();
        asOwner("DELETE FROM audit.audit_event WHERE stream = '" + ACME_STREAM + "'");
        asOwner("DELETE FROM audit.stream_head WHERE stream = '" + ACME_STREAM + "'");
        asOwner("DELETE FROM audit.chain_anchor WHERE stream = '" + ACME_STREAM + "'");

        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();

        assertThat(report.streams()).anyMatch(r -> r.stream().equals(ACME_STREAM)
                && r.problem() == Problem.DIGEST_MISMATCH);
    }

    @Test
    @DisplayName("the runtime user still cannot delete an audit row, or a removal record, itself: SQLSTATE 42501")
    void runtimeUserStillCannotDeleteDirectly() throws Exception {
        try (Connection runtime = AuditDatabase.asRuntime(); Statement statement = runtime.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate("DELETE FROM audit.audit_event"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            assertThatThrownBy(() -> statement.executeUpdate("DELETE FROM audit.tenant_removal"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO audit.tenant_removal VALUES ('acme', 'x', 1,"
                    + " '" + "c".repeat(64) + "', now(), gen_random_uuid())"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
        assertThat(count("SELECT count(*) FROM audit.audit_event")).isEqualTo(5);
    }

    @Test
    @DisplayName("the function refuses a non-slug: '%', '' and null remove nothing; no one but the runtime user may call it")
    void functionRefusesANonSlug() throws Exception {
        for (String bad : new String[] {"%", "", null, "a%", "_cme", "ACME", "acme/"}) {
            try (Connection runtime = AuditDatabase.asRuntime();
                 PreparedStatement statement = runtime.prepareStatement(
                         "SELECT * FROM audit.remove_tenant_streams(?, gen_random_uuid())")) {
                statement.setString(1, bad);
                assertThatThrownBy(statement::executeQuery).as("tenant %s", bad)
                        .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("22023"));
            }
        }
        assertThat(count("SELECT count(*) FROM audit.audit_event")).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM audit.tenant_removal")).isZero();
        assertThat(count("SELECT count(*) FROM information_schema.routine_privileges WHERE routine_schema = 'audit'"
                + " AND routine_name = 'remove_tenant_streams' AND grantee = 'PUBLIC'")).isZero();
        assertThat(text("SELECT prosecdef::text || '|' || array_to_string(proconfig, ',') FROM pg_proc"
                + " WHERE proname = 'remove_tenant_streams'")).isEqualTo("true|search_path=audit, pg_temp");
    }

    @Test
    @DisplayName("the result is published on the result topic: key <slug>:audit, the schema's fields, service and context audit")
    void resultIsPublished() throws Exception {
        UUID command = command("remove-audit", "acme");

        ConsumerRecord<String, String> result = awaitResult(command);

        assertThat(result.key()).isEqualTo("acme:audit");
        assertThat(resultSchema.validate(result.value(), InputFormat.JSON)).isEmpty();
        JsonNode body = JSON.readTree(result.value());
        assertThat(body.get("kind").stringValue()).isEqualTo("remove-audit");
        assertThat(body.get("service").stringValue()).isEqualTo("audit");
        assertThat(body.get("context").stringValue()).isEqualTo("audit");
        assertThat(body.get("status").stringValue()).isEqualTo("succeeded");
        assertThat(body.get("tenantId").stringValue()).isEqualTo("acme");
        assertThat(body.get("commandId").stringValue()).isEqualTo(command.toString());
        assertThat(body.get("error").isNull()).isTrue();
    }

    @Test
    @DisplayName("a second removal of the same tenant removes nothing and succeeds: the first removal's heads stay")
    void secondRemovalIsANoOpAndSucceeds() throws Exception {
        UUID first = command("remove-audit", "acme");
        awaitResult(first);
        UUID second = command("remove-audit", "acme");

        ConsumerRecord<String, String> result = awaitResult(second);

        assertThat(JSON.readTree(result.value()).get("status").stringValue()).isEqualTo("succeeded");
        assertThat(text("SELECT command_id::text FROM audit.tenant_removal")).isEqualTo(first.toString());
        assertThat(count("SELECT count(*) FROM audit.tenant_removal")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'beta'")).isEqualTo(2);
    }

    @Test
    @DisplayName("a tenant whose slug is a prefix of another's removes only its own streams")
    void aPrefixSlugRemovesOnlyItsOwnStreams() throws Exception {
        send(APPOINTMENT, "acme-eu", event());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme-eu'") == 1);

        awaitResult(command("remove-audit", "acme"));

        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme-eu'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream = 'acme-eu/appointment.audit.v1:0'"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("with tenancy off there is no command listener, removal or result bean: the topic is never read")
    void commandsIgnoredWhenTenancyOff() {
        try (ConfigurableApplicationContext off = AuditApplication.start(
                "--AUDIT_DB_URL=" + AuditDatabase.POSTGRES.getJdbcUrl(),
                "--AUDIT_DB_USER=" + AuditDatabase.RUNTIME,
                "--AUDIT_DB_PASSWORD=" + AuditDatabase.RUNTIME_PASSWORD,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--AUDIT_DIGEST_DESTINATION=" + digests.toUri(),
                "--AUDIT_DIGEST_KEY=" + AuditDatabase.DIGEST_KEY)) {
            assertThat(off.getBeanNamesForType(TenantCommandListener.class)).isEmpty();
            assertThat(off.getBeanNamesForType(TenantRemoval.class)).isEmpty();
            assertThat(off.getBeanNamesForType(TenantCommandResults.class)).isEmpty();
            assertThat(off.getBeanNamesForType(ResultSender.class)).isEmpty();
        }
        assertThat(context.getBeanNamesForType(TenantCommandListener.class)).hasSize(1);
    }

    @Test
    @DisplayName("an audit event and an activity record for a removed tenant are dropped: nothing stored, nothing"
            + " quarantined, counted, and verifyAll stays intact")
    void recordForARemovedTenantIsNotStored() throws Exception {
        MeterRegistry meters = context.getBean(MeterRegistry.class);
        awaitResult(command("remove-audit", "acme"));
        double before = meters.counter("audit.removed-tenant.dropped").count();

        send(APPOINTMENT, "acme", event());
        send(ACTIVITY, "acme", activity());
        // Records on a partition are handled in order: once the later beta record is stored, the acme one was handled.
        send(APPOINTMENT, "beta", event());
        send(ACTIVITY, "beta", activity());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'beta'") == 3
                && count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'beta'") == 2);

        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme' OR stream LIKE 'acme/%'"))
                .isZero();
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'acme'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream LIKE 'acme/%'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'acme'")).isZero();
        assertThat(meters.counter("audit.removed-tenant.dropped").count() - before).isGreaterThanOrEqualTo(2);
        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();
        assertThat(report.intact()).as(report.toString()).isTrue();
    }

    @Test
    @DisplayName("a tenant with only activity records, or with nothing, is removed too: a later audit event and activity"
            + " record of it are dropped, counted, and verifyAll stays intact")
    void tenantWithoutStreamsIsRemovedToo() throws Exception {
        MeterRegistry meters = context.getBean(MeterRegistry.class);
        send(ACTIVITY, "gamma", activity());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'gamma'") == 1);
        UUID gamma = command("remove-audit", "gamma");
        awaitResult(gamma);
        UUID delta = command("remove-audit", "delta");
        awaitResult(delta);
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'gamma'")).isZero();
        assertThat(text("SELECT string_agg(tenant_id || '|' || command_id, ',' ORDER BY tenant_id) FROM audit.removed_tenant"))
                .isEqualTo("delta|" + delta + ",gamma|" + gamma);
        double before = meters.counter("audit.removed-tenant.dropped").count();

        for (String tenant : List.of("gamma", "delta")) {
            send(APPOINTMENT, tenant, event());
            send(ACTIVITY, tenant, activity());
        }
        send(APPOINTMENT, "beta", event());
        send(ACTIVITY, "beta", activity());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'beta'") == 3
                && count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'beta'") == 2);

        assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id IN ('gamma', 'delta')"
                + " OR stream LIKE 'gamma/%' OR stream LIKE 'delta/%'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id IN ('gamma', 'delta')")).isZero();
        assertThat(count("SELECT count(*) FROM audit.stream_head WHERE stream LIKE 'gamma/%' OR stream LIKE 'delta/%'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id IN ('gamma', 'delta')")).isZero();
        assertThat(meters.counter("audit.removed-tenant.dropped").count() - before).isGreaterThanOrEqualTo(4);
        VerificationReport report = context.getBean(ChainVerifier.class).verifyAll();
        assertThat(report.intact()).as(report.toString()).isTrue();
    }

    @Test
    @DisplayName("a removed tenant's audit record that cannot be read is dropped and counted, never quarantined")
    void removedTenantsMalformedRecordIsDroppedNotQuarantined() throws Exception {
        MeterRegistry meters = context.getBean(MeterRegistry.class);
        awaitResult(command("remove-audit", "beta"));
        double before = meters.counter("audit.removed-tenant.dropped").count();
        double quarantinedBefore = quarantinedCount(meters);

        send(APPOINTMENT, "beta", "{not json".getBytes(StandardCharsets.UTF_8));
        // Records on a partition are handled in order: once the later acme record is stored, the beta one was handled.
        send(APPOINTMENT, "acme", event());
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'") == 4);

        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'beta'")).isZero();
        assertThat(meters.counter("audit.removed-tenant.dropped").count() - before).isEqualTo(1);
        // Only the recoverer counts this: a record read before its tenant was looked at would fail 3 times, reach the
        // recoverer and be refused by the store there, which the two lines above cannot tell from a drop.
        assertThat(quarantinedCount(meters) - quarantinedBefore).as("records that reached the recoverer").isZero();
    }

    @Test
    @DisplayName("the quarantine refuses a removed tenant's record under the tenant's lock; a live tenant's is stored")
    void quarantineRefusesARemovedTenant() throws Exception {
        QuarantineStore quarantine = context.getBean(QuarantineStore.class);
        awaitResult(command("remove-audit", "beta"));

        quarantine.quarantine(quarantined(7L), IllegalArgumentException.class, "beta");
        quarantine.quarantine(quarantined(8L), IllegalArgumentException.class, "acme");

        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'beta'")).isZero();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'acme'")).isEqualTo(2);
    }

    @Test
    @DisplayName("the runtime user reads the removed-tenant markers but cannot write or delete one: SQLSTATE 42501")
    void runtimeUserCannotWriteAMarker() throws Exception {
        try (Connection runtime = AuditDatabase.asRuntime(); Statement statement = runtime.createStatement()) {
            statement.executeQuery("SELECT count(*) FROM audit.removed_tenant").close();
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO audit.removed_tenant VALUES ('acme', now(), gen_random_uuid())"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
            assertThatThrownBy(() -> statement.executeUpdate("DELETE FROM audit.removed_tenant"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    @Test
    @DisplayName("the removal and the tenant's appends take one lock: neither runs while the other holds it")
    void removalAndAppendShareThePerTenantLock() throws Exception {
        try (Connection holder = AuditDatabase.asRuntime()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(hashtext('audit-tenant:acme'))");
            }
            // The removal waits for the lock: cut off after a second, it has removed nothing. Another tenant's does not wait.
            try (Connection runtime = AuditDatabase.asRuntime(); Statement statement = runtime.createStatement()) {
                statement.execute("SET statement_timeout = '1s'");
                assertThatThrownBy(() -> statement.executeQuery("SELECT * FROM audit.remove_tenant_streams('acme', gen_random_uuid())"))
                        .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("57014"));
                statement.executeQuery("SELECT * FROM audit.remove_tenant_streams('zeta', gen_random_uuid())").close();
            }
            // An append of the same tenant waits too.
            send(APPOINTMENT, "acme", event());
            send(ACTIVITY, "acme", activity());
            Thread.sleep(2000);
            assertThat(count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'")).isEqualTo(3);
            assertThat(count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'acme'")).isEqualTo(1);
            holder.rollback();
        }
        await().atMost(WAIT).until(() -> count("SELECT count(*) FROM audit.audit_event WHERE tenant_id = 'acme'") == 4
                && count("SELECT count(*) FROM audit.activity_record WHERE tenant_id = 'acme'") == 2);
        assertThat(text("SELECT string_agg(tenant_id, ',') FROM audit.removed_tenant")).isEqualTo("zeta");
    }

    private static UUID command(String kind, String tenant) throws Exception {
        UUID id = UUID.randomUUID();
        String value = """
                {"commandId":"%s","tenantId":"%s","kind":"%s","at":"%s"}""".formatted(id, tenant, kind, Instant.now());
        producer.send(new ProducerRecord<>(COMMANDS, tenant.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8))).get(30, TimeUnit.SECONDS);
        return id;
    }

    /** The result for {@code command}: polled from the result topic until it is there. */
    private static ConsumerRecord<String, String> awaitResult(UUID command) {
        List<ConsumerRecord<String, String>> seen = new ArrayList<>();
        await().atMost(WAIT).until(() -> {
            results.poll(Duration.ofMillis(500)).forEach(seen::add);
            return seen.stream().anyMatch(r -> r.value().contains(command.toString()));
        });
        return seen.stream().filter(r -> r.value().contains(command.toString())).findFirst().orElseThrow();
    }

    private static void send(String topic, String tenant, byte[] value) throws Exception {
        producer.send(new ProducerRecord<byte[], byte[]>(topic, (Integer) null, (byte[]) null, value,
                List.<Header>of(new RecordHeader("tenant-id", tenant.getBytes(StandardCharsets.UTF_8)))))
                .get(30, TimeUnit.SECONDS);
    }

    private static byte[] event() {
        return ("""
                {"auditId": "%s", "service": "appointment", "serviceVersion": "1.4.0", "entityType": "Booking",
                 "entityId": "%s", "subjectId": null, "action": "UPDATED", "actor": "user-7", "actorType": "USER",
                 "actorRoles": ["patient"], "occurredAt": "%s", "traceId": null, "clientRequestId": null,
                 "purpose": null, "changes": {"status": {"before": "NEW", "after": "PAID"}}}""")
                .formatted(UUID.randomUUID(), UUID.randomUUID(), Instant.now()).getBytes(StandardCharsets.UTF_8);
    }

    /** {@code elioo.audit.quarantined} for the appointment topic: counted by the listeners' recoverer only. */
    private static double quarantinedCount(MeterRegistry meters) {
        Counter counter = meters.find("elioo.audit.quarantined").tag("topic", APPOINTMENT).counter();
        return counter == null ? 0 : counter.count();
    }

    private static QuarantinedRecord quarantined(long offset) {
        return new QuarantinedRecord(APPOINTMENT, 0, offset, null, "{not json".getBytes(StandardCharsets.UTF_8), List.of());
    }

    private static byte[] activity() {
        return ("""
                {"time":"%s","status":200,"durationMs":42,"userId":"user-7","method":"GET","route":"/api/v2/bookings/{id}",
                 "traceId":"4bf92f3577b34da6a3ce929d0e0e4736","clientIp":"203.0.113.7","appVersion":"elioo-patient/3.8.1",
                 "platform":"iOS 18.2","gatewayInstance":"gateway-1"}""").formatted(Instant.now())
                .getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> digestNames() throws IOException {
        try (Stream<Path> files = Files.list(digests)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }

    private static void asOwner(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner(); Statement statement = owner.createStatement()) {
            assertThat(statement.executeUpdate(sql)).as(sql).isPositive();
        }
    }

    private static long count(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String text(String sql) throws SQLException {
        try (Connection owner = AuditDatabase.asOwner();
             PreparedStatement statement = owner.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("a quarantined record holds the tenant's lock from the removed-tenant check to its INSERT: one"
            + " transaction, so a removal cannot commit between them")
    void quarantineChecksAndInsertsInOneTransaction() throws Exception {
        QuarantineStore quarantine = context.getBean(QuarantineStore.class);
        java.util.concurrent.CompletableFuture<Boolean> stored;
        try (Connection owner = AuditDatabase.asOwner()) {
            owner.setAutoCommit(false);
            try (Statement statement = owner.createStatement()) {
                // SHARE lets reads through and holds every write: the INSERT waits here, after the check ran.
                statement.execute("LOCK TABLE audit.audit_quarantine IN SHARE MODE");
            }
            stored = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> quarantine.quarantine(quarantined(9L), IllegalArgumentException.class, "beta"));
            await().atMost(WAIT).until(() -> count("SELECT count(*) FROM pg_locks WHERE locktype = 'relation'"
                    + " AND relation = 'audit.audit_quarantine'::regclass AND NOT granted") > 0);

            // The INSERT waits and the tenant's lock is still held: a removal could not take it now. Were the check
            // and the INSERT two transactions, the lock would have gone with the check's.
            assertThat(count("SELECT CASE WHEN pg_try_advisory_xact_lock(hashtext('audit-tenant:beta')) THEN 1 ELSE 0"
                    + " END")).as("the tenant's lock taken while the INSERT waits").isZero();
            owner.rollback();
        }
        assertThat(stored.get(30, TimeUnit.SECONDS)).isTrue();
        assertThat(count("SELECT count(*) FROM audit.audit_quarantine WHERE tenant_id = 'beta'")).isEqualTo(1);
    }
}
