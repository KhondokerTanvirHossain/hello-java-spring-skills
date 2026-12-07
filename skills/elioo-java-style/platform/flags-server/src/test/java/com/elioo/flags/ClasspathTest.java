package com.elioo.flags;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The server never mounts ff4j's REST module (§4): {@code ff4j-webapi} is JAX-RS, needs Jersey,
 * drags javax-era Swagger 1, and lets a read-only caller wipe every flag. None of it may reach the
 * classpath, not even through another library.
 */
@DisplayName("Classpath")
class ClasspathTest {

    @Test
    @DisplayName("has no ff4j-webapi, no Jersey and no Swagger 1")
    void noWebapiJerseyOrSwagger1() {
        for (String className : new String[] {
                "org.ff4j.web.api.resources.FF4jResource",
                "org.glassfish.jersey.server.ResourceConfig",
                "io.swagger.annotations.Api"}) {
            assertThatThrownBy(() -> Class.forName(className))
                    .as(className)
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }
}
