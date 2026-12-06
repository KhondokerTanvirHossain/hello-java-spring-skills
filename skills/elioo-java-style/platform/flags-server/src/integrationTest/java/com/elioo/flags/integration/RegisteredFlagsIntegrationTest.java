package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.store.RegisteredFlags;
import com.elioo.flags.store.RegisteredFlags.Kind;
import com.elioo.flags.store.RegisteredFlags.RegisteredFlag;

@DisplayName("Registered flags")
class RegisteredFlagsIntegrationTest extends AbstractFlagsServerTest {

    private final String uid = "t3-route-" + UUID.randomUUID();

    @Autowired
    private RegisteredFlags registered;

    @AfterEach
    void cleanUp() {
        ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid = :u").param("u", uid).update();
    }

    @Test
    @DisplayName("an older registration never moves last_registered_at back, and first_registered_at is kept")
    void anOlderTouchKeepsTheNewerLastRegistration() {
        Instant t1 = Instant.parse("2026-05-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-05-02T10:00:00Z");

        registered.touch(uid, Kind.ROUTE, "svc", true, t1);
        registered.touch(uid, Kind.ROUTE, "svc", true, t2);
        registered.touch(uid, Kind.ROUTE, "svc", false, t1);

        RegisteredFlag flag = registered.all().stream().filter(f -> f.uid().equals(uid)).findFirst().orElseThrow();
        assertThat(flag.firstRegisteredAt()).isEqualTo(t1);
        assertThat(flag.lastRegisteredAt()).isEqualTo(t2);
        assertThat(flag.released()).isFalse();
    }
}
