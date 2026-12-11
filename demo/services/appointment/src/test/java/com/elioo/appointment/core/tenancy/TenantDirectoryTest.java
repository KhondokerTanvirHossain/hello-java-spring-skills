package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** The in-memory read model of {@code platform.tenant.v1} (P51, R2): the newest record per tenant wins. */
@DisplayName("TenantDirectory")
class TenantDirectoryTest {

    private final TenantDirectory directory = new TenantDirectory();
    private final Logger directoryLog = (Logger) LoggerFactory.getLogger(TenantDirectory.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void captureLog() {
        logged.start();
        directoryLog.addAppender(logged);
    }

    @AfterEach
    void releaseLog() {
        directoryLog.detachAppender(logged);
    }

    private static String record(String id, String status, String plan, String updatedAt) {
        return """
                {"id": "%s", "status": "%s", "modes": ["realm"],
                 "identity": {"realm": "%s", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "%s", "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(id, status, id, id, plan, updatedAt);
    }

    @Test
    @DisplayName("a record with a newer updatedAt replaces the one held")
    void newerUpdatedAtWins() {
        directory.apply("alpha", record("alpha", "provisioning", "old", "2026-12-08T09:00:00Z"));
        directory.apply("alpha", record("alpha", "active", "new", "2026-12-08T10:00:00Z"));

        assertThat(directory.find("alpha")).hasValueSatisfying(held -> {
            assertThat(held.status()).isEqualTo(TenantStatus.ACTIVE);
            assertThat(held.plan()).isEqualTo("new");
        });
        assertThat(directory.all()).hasSize(1);
    }

    @Test
    @DisplayName("a record with an older updatedAt than the one held is ignored")
    void olderUpdatedAtIgnored() {
        directory.apply("alpha", record("alpha", "active", "new", "2026-12-08T10:00:00Z"));
        directory.apply("alpha", record("alpha", "provisioning", "old", "2026-12-08T09:00:00Z"));

        assertThat(directory.find("alpha")).hasValueSatisfying(held -> assertThat(held.plan()).isEqualTo("new"));
    }

    @Test
    @DisplayName("a null value is ignored and logs exactly one WARN")
    void nullValueIgnoredWithOneWarn() {
        directory.apply("alpha", record("alpha", "active", "standard", "2026-12-08T10:00:00Z"));

        directory.apply("alpha", null);

        assertThat(directory.find("alpha")).isPresent();
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.WARN).hasSize(1);
    }

    @Test
    @DisplayName("an invalid record is ignored, with a WARN that holds neither its text nor an exception message")
    void invalidRecordIgnoredWithoutItsText() {
        directory.apply("alpha", "{\"id\": \"alpha\", \"status\": \"hibernating-secret\"}");

        assertThat(directory.all()).isEmpty();
        assertThat(logged.list).filteredOn(event -> event.getLevel() == Level.WARN).hasSize(1)
                .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain("hibernating-secret"));
    }

    @Test
    @DisplayName("the directory is not caught up until it is marked")
    void notCaughtUpUntilMarked() {
        assertThat(directory.caughtUp()).isFalse();
        directory.apply("alpha", record("alpha", "active", "standard", "2026-12-08T10:00:00Z"));
        assertThat(directory.caughtUp()).isFalse();

        directory.markCaughtUp();

        assertThat(directory.caughtUp()).isTrue();
    }

    @Test
    @DisplayName("a listener sees every record applied, and none that was ignored")
    void listenersSeeEveryApply() {
        List<String> seen = new ArrayList<>();
        directory.onChange(changed -> seen.add(changed.id() + ":" + changed.status()));

        directory.apply("alpha", record("alpha", "provisioning", "standard", "2026-12-08T09:00:00Z"));
        directory.apply("beta", record("beta", "active", "standard", "2026-12-08T09:00:00Z"));
        directory.apply("alpha", record("alpha", "active", "standard", "2026-12-08T10:00:00Z"));
        directory.apply("alpha", record("alpha", "suspended", "standard", "2026-12-08T08:00:00Z"));
        directory.apply("alpha", null);

        assertThat(seen).containsExactly("alpha:PROVISIONING", "beta:ACTIVE", "alpha:ACTIVE");
    }

    @Test
    @DisplayName("a listener that throws neither stops the others nor the apply")
    void failingListenerDoesNotStopTheRest() {
        List<String> seen = new ArrayList<>();
        directory.onChange(changed -> {
            throw new IllegalStateException("listener broke");
        });
        directory.onChange(changed -> seen.add(changed.id()));

        directory.apply("alpha", record("alpha", "active", "standard", "2026-12-08T10:00:00Z"));

        assertThat(seen).containsExactly("alpha");
        assertThat(directory.find("alpha")).isPresent();
    }
}
