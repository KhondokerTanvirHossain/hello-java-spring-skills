package com.elioo.tenants.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Slug")
class SlugTest {

    private static boolean valid(String slug) {
        return Slug.valid(slug);
    }

    @Test
    @DisplayName("a slug is 2 to 31 characters, starts with a letter, has no double hyphen and does not end in one")
    void slugRules() {
        assertThat(valid("acme")).isTrue();
        assertThat(valid("a1-b")).isTrue();
        assertThat(valid("ab")).isTrue();
        assertThat(valid("a" + "b".repeat(30))).isTrue();

        assertThat(valid("a")).as("one character").isFalse();
        assertThat(valid("1a")).as("starts with a digit").isFalse();
        assertThat(valid("Acme")).as("upper case").isFalse();
        assertThat(valid("a--b")).as("double hyphen: two slugs would share one schema name").isFalse();
        assertThat(valid("acme-")).as("ends in a hyphen").isFalse();
        assertThat(valid("a" + "b".repeat(31))).as("32 characters").isFalse();
        assertThat(valid("a_b")).as("underscore").isFalse();
        assertThat(valid("")).isFalse();
        assertThat(valid(null)).isFalse();
    }

    @Test
    @DisplayName("the schema, role, realm and API client names are built from the slug")
    void schemaAndRoleNames() {
        assertThat(Slug.schema("st-marys")).isEqualTo("t_st_marys");
        assertThat(Slug.role("st-marys", "clinic", false)).isEqualTo("t_st_marys__clinic_rw");
        assertThat(Slug.role("st-marys", "clinic", true)).isEqualTo("t_st_marys__clinic_ro");
        assertThat(Slug.realm("t-", "st-marys")).isEqualTo("t-st-marys");
        assertThat(Slug.apiClientId("st-marys")).isEqualTo("api-st-marys");
    }

    @Test
    @DisplayName("the longest slug with the longest context still gives a role name of 63 bytes")
    void longestRoleNameFitsPostgres() {
        String slug = "a" + "b".repeat(30);
        assertThat(Slug.role(slug, "c".repeat(25), false).length()).isEqualTo(63);
    }
}
