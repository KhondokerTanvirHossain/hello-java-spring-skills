package com.elioo.tenants.identity;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepFailedException;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs the Keycloak overlay ({@code apply-overlay.sh}, GUIDE §18) for one realm, as a subprocess. The overlay's values
 * go in a 0600 env file the run renders and deletes; the admin account goes in the process environment and never in the
 * file. What the overlay prints is logged at INFO after anything that looks like a credential is masked.
 */
@Slf4j
public class OverlayRunner {

    private static final Pattern SUMMARY = Pattern.compile("^overlay: (\\d+) changes?$");
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(password|secret|token)=\\S+");
    private static final String FAIL = "FAIL ";
    private static final String MASK = "***";

    private final RegistryProperties.Keycloak settings;
    private final Duration timeout;

    public OverlayRunner(RegistryProperties.Keycloak settings, Duration timeout) {
        this.settings = settings;
        this.timeout = timeout;
    }

    /**
     * A value of the system's overlay env file (for example the gateway's client id), or null when it has none.
     *
     * @throws StepFailedException the file cannot be read
     */
    public String systemValue(String key) {
        String prefix = key + "=";
        return systemLines().stream().map(String::strip).filter(line -> line.startsWith(prefix)).map(line -> line.substring(prefix.length()).strip())
                .findFirst().orElse(null);
    }

    private List<String> systemLines() {
        try {
            return Files.readAllLines(Path.of(settings.overlayEnv()));
        } catch (IOException e) {
            throw new StepFailedException("the system's overlay env file cannot be read", e);
        }
    }

    /**
     * Runs the overlay for the realm.
     *
     * @throws StepFailedException the overlay exited with another code than 0, timed out or could not start; the message is
     *                             {@code overlay exited <n>: <last FAIL line>} and never holds a credential
     */
    public OverlayResult run(OverlayRequest request) {
        if (settings.adminPassword() == null || settings.adminPassword().isEmpty()) {
            throw new StepFailedException("the Keycloak admin password is not configured");
        }
        String env = OverlayEnv.render(systemLines(), settings, request);
        Path file = null;
        try {
            file = Files.createTempFile("registry-overlay-", ".env",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, env);
            return execute(file, request);
        } catch (IOException e) {
            throw new StepFailedException("the overlay could not be started: " + e.getClass().getSimpleName(), e);
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    log.warn("The overlay env file {} could not be deleted: {}", file, e.getClass().getSimpleName());
                }
            }
        }
    }

    private OverlayResult execute(Path envFile, OverlayRequest request) throws IOException {
        List<String> command = new ArrayList<>(List.of("bash", Path.of(settings.overlayDir(), "apply-overlay.sh").toString(),
                "--env", envFile.toString()));
        if (request.createRealm()) {
            command.add("--create-realm");
        }
        if (request.apiClientSlug() != null) {
            command.add("--api-client");
            command.add(request.apiClientSlug());
        }
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        OverlayEnv.KEYS.forEach(environment::remove);
        environment.remove("TEST_USER_PASSWORD");
        environment.put("KCADM", settings.kcadm());
        environment.put("KC_ADMIN_USER", settings.adminUser());
        environment.put("KC_ADMIN_PASSWORD", settings.adminPassword());
        Process process = builder.start();

        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Thread reader = Thread.ofVirtual().start(() -> read(process, request.realm(), lines));
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                reader.join(Duration.ofSeconds(5));
                throw new StepFailedException("overlay timed out after " + timeout);
            }
            reader.join();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new StepFailedException("overlay was interrupted", e);
        }
        List<String> output = List.copyOf(lines);
        int code = process.exitValue();
        if (code != 0) {
            String last = null;
            for (String line : output) {
                if (line.startsWith(FAIL)) {
                    last = line;
                }
            }
            throw new StepFailedException("overlay exited " + code + (last == null ? "" : ": " + last));
        }
        for (int i = output.size() - 1; i >= 0; i--) {
            Matcher summary = SUMMARY.matcher(output.get(i));
            if (summary.matches()) {
                return new OverlayResult(Integer.parseInt(summary.group(1)), output);
            }
        }
        throw new StepFailedException("overlay exited 0 without its summary line");
    }

    private void read(Process process, String realm, List<String> lines) {
        try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = out.readLine()) != null) {
                String safe = mask(line);
                lines.add(safe);
                log.info("overlay {}: {}", realm, safe);
            }
        } catch (IOException e) {
            log.warn("The overlay's output could not be read: {}", e.getClass().getSimpleName());
        }
    }

    /** The line with the admin password, the shared client secrets and any {@code password=}-like pair replaced by ***. */
    private String mask(String line) {
        String safe = line;
        for (String secret : new String[] {settings.adminPassword(), settings.gatewayClientSecret(), settings.auditConsoleClientSecret()}) {
            if (secret != null && !secret.isEmpty()) {
                safe = safe.replace(secret, MASK);
            }
        }
        return CREDENTIAL.matcher(safe).replaceAll("$1=" + MASK);
    }
}
