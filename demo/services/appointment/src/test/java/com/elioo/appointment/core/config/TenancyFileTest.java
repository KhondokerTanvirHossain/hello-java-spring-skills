package com.elioo.appointment.core.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;

/**
 * The isolation a service's {@code tenancy.properties} sets by default (P51, R20): the stated default of the variable,
 * a plain value as it is, {@code schema} when the file names none, and nothing without the file.
 */
@DisplayName("TenancyFile")
class TenancyFileTest {

    @Test
    @DisplayName("the default the variable states: schema as the layer has it, rls as an identity-only service has it")
    void statedDefault() {
        assertThat(TenancyFile.isolation(file("elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:schema}")))
                .contains("schema");
        assertThat(TenancyFile.isolation(file("elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:rls}")))
                .contains("rls");
    }

    @Test
    @DisplayName("a plain value as it is, and schema when the file names no isolation")
    void plainValueOrSchema() {
        assertThat(TenancyFile.isolation(file("elioo.tenancy.isolation=rls"))).contains("rls");
        assertThat(TenancyFile.isolation(file("elioo.tenancy.enabled=true"))).contains("schema");
    }

    @Test
    @DisplayName("nothing without the file")
    void noFile() {
        assertThat(TenancyFile.isolation(new ClassPathResource("no-such/tenancy.properties"))).isEmpty();
    }

    private static ByteArrayResource file(String content) {
        return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8));
    }
}
