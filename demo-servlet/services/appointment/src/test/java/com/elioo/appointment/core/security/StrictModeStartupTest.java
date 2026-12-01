package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import com.elioo.appointment.core.config.ClockConfig;

import tools.jackson.databind.json.JsonMapper;

/** Startup refuses a security setup that cannot do what its mode promises (decided: D4). */
@DisplayName("Strict mode startup")
class StrictModeStartupTest {

    private static JwtDecoder refusingDecoder() {
        return token -> {
            throw new BadJwtException("test decoder");
        };
    }

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withUserConfiguration(SecurityConfig.class, SecurityErrorWriter.class, ClockConfig.class)
            .withBean(JsonMapper.class, JsonMapper::new)
            .withBean(JwtDecoder.class, StrictModeStartupTest::refusingDecoder)
            .withPropertyValues("spring.security.oauth2.resourceserver.jwt.audiences=elioo-test");

    @Test
    @DisplayName("fails to start without a TokenRevocationCheck bean, and says so")
    void failsWithoutRevocationCheck() {
        runner.withPropertyValues("elioo.security.mode=strict")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("TokenRevocationCheck"));
    }

    @Test
    @DisplayName("starts with one")
    void startsWithRevocationCheck() {
        runner.withPropertyValues("elioo.security.mode=strict")
                .withBean(TokenRevocationCheck.class, () -> jwt -> false)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("standard mode needs none")
    void standardNeedsNone() {
        runner.run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("standard mode refuses to start without an audience: a token for another service would pass")
    void standardWithoutAudienceFails() {
        new WebApplicationContextRunner()
                .withUserConfiguration(SecurityConfig.class, SecurityErrorWriter.class, ClockConfig.class)
                .withBean(JsonMapper.class, JsonMapper::new)
                .withBean(JwtDecoder.class, StrictModeStartupTest::refusingDecoder)
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("audiences"));
    }

    @Test
    @DisplayName("trust-gateway mode needs no audience")
    void trustGatewayNeedsNoAudience() {
        new WebApplicationContextRunner()
                .withUserConfiguration(SecurityConfig.class, SecurityErrorWriter.class, ClockConfig.class)
                .withBean(JsonMapper.class, JsonMapper::new)
                .withPropertyValues("elioo.security.mode=trust-gateway")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
