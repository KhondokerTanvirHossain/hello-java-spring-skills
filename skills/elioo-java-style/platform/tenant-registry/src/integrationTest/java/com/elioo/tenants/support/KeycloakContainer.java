package com.elioo.tenants.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * One Keycloak for the whole integration run: the image the overlay targets, in development mode. The overlay needs a
 * kcadm.sh on the host (the registry's image carries one copied from this image), so the script and its client jar are
 * copied out of the container into a temporary folder laid out as Keycloak's own ({@code bin/kcadm.sh},
 * {@code bin/client/keycloak-admin-cli-26.8.2.jar}, {@code bin/client/lib/*.jar}).
 */
public final class KeycloakContainer {

    public static final String ADMIN_USER = "admin";
    public static final String ADMIN_PASSWORD = "admin-test-password";
    private static final String VERSION = "26.8.2";

    public static final GenericContainer<?> KEYCLOAK = new GenericContainer<>("quay.io/keycloak/keycloak:" + VERSION)
            .withCommand("start-dev")
            .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", ADMIN_USER)
            .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", ADMIN_PASSWORD)
            .withEnv("KC_HEALTH_ENABLED", "true")
            .withExposedPorts(8080, 9000)
            .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(4)));

    private static final Path KCADM;

    static {
        KEYCLOAK.start();
        try {
            Path bin = Files.createTempDirectory("kcadm").resolve("bin");
            Files.createDirectories(bin.resolve("client"));
            Path script = bin.resolve("kcadm.sh");
            KEYCLOAK.copyFileFromContainer("/opt/keycloak/bin/kcadm.sh", script.toString());
            KEYCLOAK.copyFileFromContainer("/opt/keycloak/bin/client/keycloak-admin-cli-" + VERSION + ".jar",
                    bin.resolve("client").resolve("keycloak-admin-cli-" + VERSION + ".jar").toString());
            // kcadm loads its crypto providers from client/lib (-Dkc.lib.dir); without them it fails with a NullPointerException.
            Files.createDirectories(bin.resolve("client").resolve("lib"));
            for (String jar : KEYCLOAK.execInContainer("ls", "/opt/keycloak/bin/client/lib").getStdout().split("\\s+")) {
                if (!jar.isBlank()) {
                    KEYCLOAK.copyFileFromContainer("/opt/keycloak/bin/client/lib/" + jar, bin.resolve("client").resolve("lib").resolve(jar).toString());
                }
            }
            if (!script.toFile().setExecutable(true, false)) {
                throw new IllegalStateException("cannot make kcadm.sh executable");
            }
            KCADM = script;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private KeycloakContainer() {
    }

    /** Keycloak's base URL on the host. */
    public static String url() {
        return "http://" + KEYCLOAK.getHost() + ":" + KEYCLOAK.getMappedPort(8080);
    }

    /** The host's copy of kcadm.sh. */
    public static String kcadm() {
        return KCADM.toString();
    }
}
