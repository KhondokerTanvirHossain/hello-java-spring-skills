package com.elioo.appointment.core.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

/**
 * The tenancy a service is built for, as its {@code tenancy.properties} states it (P51, R20): none without the file (a
 * service without tenancy has none); else the isolation the file sets by default,
 * {@code elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:<default>}}: {@code schema}, a schema per tenant, or
 * {@code rls}, identity only. The tests that differ by it ask here, so they decide alike: the integration tests' seam
 * ({@code TestTenancy}) and {@code TenancyArchitectureTest}. The running service binds {@code elioo.tenancy.isolation}
 * instead, which the environment may override.
 */
public final class TenancyFile {

    /** A default the file states, {@code ${VARIABLE:<default>}}. */
    private static final Pattern DEFAULT = Pattern.compile("\\$\\{[A-Z_]+:(.*)}");

    private TenancyFile() {
    }

    /** The isolation this service's {@code tenancy.properties} sets by default; empty without the file. */
    public static Optional<String> isolation() {
        return isolation(new ClassPathResource("tenancy.properties"));
    }

    /** The isolation {@code file} sets by default ({@code schema} when it names none); empty when there is no such file. */
    static Optional<String> isolation(Resource file) {
        if (!file.exists()) {
            return Optional.empty();
        }
        try {
            String isolation = PropertiesLoaderUtils.loadProperties(file)
                    .getProperty("elioo.tenancy.isolation", "schema").trim();
            Matcher stated = DEFAULT.matcher(isolation);
            return Optional.of(stated.matches() ? stated.group(1) : isolation);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
