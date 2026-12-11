package com.elioo.appointment.core.migrate;

import java.time.Duration;
import java.util.Optional;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code elioo.migrate.*} (P51): how a migrate run reaches the database. The migrator is a login of its
 * own, with the right to change the schema; the service's runtime login never is.
 *
 * @param mode             the run's {@code --elioo.migrate}, blank in a normal run
 *                         ({@code elioo.migrate.mode=${elioo.migrate:}} in application.properties)
 * @param username         the migrator's login ({@code MIGRATOR_DB_USERNAME}, else the service's own)
 * @param password         the migrator's password
 * @param parallelism      how many schemas migrate at once (tenancy; one schema without it)
 * @param lockWait         how long a run waits for Liquibase's changelog lock before it fails
 * @param directoryTimeout how long a run waits for the tenant directory to catch up (tenancy)
 */
@ConfigurationProperties("elioo.migrate")
@Validated
public record MigrateProperties(String mode, String username, String password,
        @Min(1) @Max(64) int parallelism, @NotNull Duration lockWait, @NotNull Duration directoryTimeout) {

    /** The run mode, empty in a normal run. */
    public Optional<MigrateMode> migrateMode() {
        return MigrateMode.of(mode);
    }

    /** Never the password (D17, P32). */
    @Override
    public String toString() {
        return "MigrateProperties[mode=" + mode + ", username=" + username + ", parallelism=" + parallelism
                + ", lockWait=" + lockWait + ", directoryTimeout=" + directoryTimeout + "]";
    }
}
