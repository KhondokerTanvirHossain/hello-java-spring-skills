package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A record key (P50, P51): the entity's id, after its tenant's slug and a colon when the service serves tenants. */
@DisplayName("EventKey")
class EventKeyTest {

    private static final UUID ID = UUID.fromString("0193a5b2-7c41-7d3e-9a10-4f2b6c8d9e01");

    @Test
    @DisplayName("<slug>:<uuid> is the tenant and the id, and is written back as it was read")
    void parsesTenantKey() {
        EventKey key = EventKey.parse("north-clinic:" + ID);

        assertThat(key.tenantId()).isEqualTo("north-clinic");
        assertThat(key.id()).isEqualTo(ID);
        assertThat(key.value()).isEqualTo("north-clinic:" + ID);
    }

    @Test
    @DisplayName("a bare UUID is the id with no tenant, as a service without tenancy keys its records")
    void parsesPlainKey() {
        EventKey key = EventKey.parse(ID.toString());

        assertThat(key.tenantId()).isNull();
        assertThat(key.id()).isEqualTo(ID);
        assertThat(key.value()).isEqualTo(ID.toString());
    }

    @Test
    @DisplayName("anything else is an invalid event naming the key, never its text: null, no UUID, a slug out of form")
    void refusesGarbage() {
        for (String garbage : new String[] {null, "", "not-a-uuid", "alpha:", ":" + ID, "Alpha:" + ID, "a:" + ID,
                "alpha:beta:" + ID, "alpha:" + ID + "x"}) {
            assertThatThrownBy(() -> EventKey.parse(garbage)).as("key %s", garbage)
                    .isInstanceOf(InvalidEventException.class)
                    .hasMessageStartingWith("key")
                    .hasMessageNotContaining(ID.toString());
        }
    }

    @Test
    @DisplayName("a key is made from an id and an optional tenant; a tenant out of form is refused")
    void makesKeys() {
        assertThat(new EventKey("alpha", ID).value()).isEqualTo("alpha:" + ID);
        assertThat(new EventKey(null, ID).value()).isEqualTo(ID.toString());
        assertThatThrownBy(() -> new EventKey("Not A Slug", ID)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventKey("alpha", null)).isInstanceOf(NullPointerException.class);
    }
}
