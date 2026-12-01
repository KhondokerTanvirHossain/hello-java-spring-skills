package com.elioo.appointment.core.config;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jdbc.repository.config.EnableJdbcAuditing;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Audit columns (GUIDE §9, decided: D11): Spring Data fills {@code @CreatedBy}, {@code @CreatedDate},
 * {@code @LastModifiedBy} and {@code @LastModifiedDate} on every save through a repository, from
 * the authenticated caller and the {@link Clock}. The columns are NOT NULL with no default, so a
 * write that bypasses auditing fails instead of storing a guess.
 *
 * <p>The caller is read from {@link SecurityContextHolder}: the request's own thread holds it. Work
 * handed to another thread does not carry it, and is written as {@code system}.
 */
@Configuration
@EnableJdbcAuditing(auditorAwareRef = "callerAuditor", dateTimeProviderRef = "clockDateTimeProvider")
public class AuditingConfig {

    /** Who writes when no caller is authenticated (a scheduled job, an event consumer). */
    public static final String SYSTEM = "system";

    @Bean
    public AuditorAware<String> callerAuditor() {
        return () -> Optional.ofNullable(SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication())
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .map(Authentication::getName)
            .or(() -> Optional.of(SYSTEM));
    }

    @Bean
    public DateTimeProvider clockDateTimeProvider(Clock clock) {
        return () -> Optional.of(Instant.now(clock));
    }
}
