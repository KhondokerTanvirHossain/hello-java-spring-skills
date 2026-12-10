package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The {@code X-Subject-Ref} value an api-client token may act for (P51, R16). */
@DisplayName("SubjectRef")
class SubjectRefTest {

    @Test
    @DisplayName("the alphabet is letters, digits, dot, underscore and hyphen")
    void acceptsTheAlphabet() {
        assertThat(SubjectRef.valid("doc-17.a_B")).isTrue();
        assertThat(SubjectRef.userIdOf("doc-17.a_B")).contains("ref:doc-17.a_B");
        assertThat(SubjectRef.valid("a".repeat(128))).isTrue();
    }

    @Test
    @DisplayName("129 characters, or none, are refused")
    void refuses129Characters() {
        assertThat(SubjectRef.valid("a".repeat(129))).isFalse();
        assertThat(SubjectRef.userIdOf("a".repeat(129))).isEmpty();
        assertThat(SubjectRef.valid("")).isFalse();
        assertThat(SubjectRef.valid(null)).isFalse();
        assertThat(SubjectRef.userIdOf(null)).isEmpty();
    }

    @Test
    @DisplayName("a space, a colon and other characters are refused")
    void refusesSpaceAndColon() {
        for (String value : new String[] {"doc 17", "ref:doc", "doc/17", "doc\n17", "döc", " doc", "doc "}) {
            assertThat(SubjectRef.valid(value)).as("value '%s'", value).isFalse();
            assertThat(SubjectRef.userIdOf(value)).as("value '%s'", value).isEmpty();
        }
    }

    @Test
    @DisplayName("the user id is the value behind the ref: prefix")
    void prefixesRef() {
        assertThat(SubjectRef.PREFIX).isEqualTo("ref:");
        assertThat(SubjectRef.userIdOf("doc-17")).contains("ref:doc-17");
    }
}
