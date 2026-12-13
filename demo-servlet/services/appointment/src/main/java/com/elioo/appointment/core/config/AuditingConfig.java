package com.elioo.appointment.core.config;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.repository.config.EnableJdbcAuditing;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;

/**
 * Audit columns (GUIDE §9, decided: D11): Spring Data fills {@code @CreatedBy}, {@code @CreatedDate},
 * {@code @LastModifiedBy} and {@code @LastModifiedDate} on every save through a repository, from
 * the authenticated caller and the {@link Clock}. The columns are NOT NULL with no default, so a
 * write that bypasses auditing fails instead of storing a guess.
 *
 * <p>The auditor is the request's recorded caller ({@link CallerArgumentResolver#currentOrNull()}): with
 * {@code X-Subject-Ref} applied (P51), {@code ref:<value>}, the same {@code userId} the log lines and the
 * audit trail record; outside a request, the authenticated token's subject. The caller is read from
 * {@code SecurityContextHolder} and the request's attributes: the request's own thread holds them. Work
 * handed to another thread does not carry them, and is written as {@code system}.
 */
@Configuration
@EnableJdbcAuditing(auditorAwareRef = "callerAuditor", dateTimeProviderRef = "clockDateTimeProvider")
public class AuditingConfig {

    /** Who writes when no caller is authenticated (a scheduled job, an event consumer). */
    public static final String SYSTEM = "system";

    @Bean
    public AuditorAware<String> callerAuditor() {
        return () -> Optional.ofNullable(CallerArgumentResolver.currentOrNull())
            .map(Caller::userId)
            .or(() -> Optional.of(SYSTEM));
    }

    @Bean
    public DateTimeProvider clockDateTimeProvider(Clock clock) {
        return () -> Optional.of(Instant.now(clock));
    }
}
