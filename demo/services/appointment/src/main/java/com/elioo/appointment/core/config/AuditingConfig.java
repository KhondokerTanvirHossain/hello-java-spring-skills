package com.elioo.appointment.core.config;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.config.EnableR2dbcAuditing;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;

import reactor.core.publisher.Mono;

/**
 * Audit columns (GUIDE §9, decided: D11): Spring Data fills {@code @CreatedBy}, {@code @CreatedDate},
 * {@code @LastModifiedBy} and {@code @LastModifiedDate} on every save through a repository, from
 * the authenticated caller and the {@link Clock}. The columns are NOT NULL with no default, so a
 * write that bypasses auditing fails instead of storing a guess.
 *
 * <p>The auditor is the request's recorded caller (the Reactor context's
 * {@link CallerContextFilter#CALLER_ATTRIBUTE}): with {@code X-Subject-Ref} applied (P51),
 * {@code ref:<value>}, the same {@code userId} the log lines and the audit trail record; outside a
 * request, the authenticated token's subject; with neither, {@code system}.
 */
@Configuration
@EnableR2dbcAuditing(auditorAwareRef = "callerAuditor", dateTimeProviderRef = "clockDateTimeProvider")
public class AuditingConfig {

    /** Who writes when no caller is authenticated (a scheduled job, an event consumer). */
    public static final String SYSTEM = "system";

    @Bean
    public ReactiveAuditorAware<String> callerAuditor() {
        return () -> Mono.deferContextual(context -> context.<Caller>getOrEmpty(CallerContextFilter.CALLER_ATTRIBUTE)
                .map(caller -> Mono.just(caller.userId()))
                .orElseGet(AuditingConfig::authenticatedName))
            .defaultIfEmpty(SYSTEM);
    }

    /** The authenticated token's subject, outside a request's recorded caller; empty for none or an anonymous one. */
    private static Mono<String> authenticatedName() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .map(Authentication::getName);
    }

    @Bean
    public DateTimeProvider clockDateTimeProvider(Clock clock) {
        return () -> Optional.of(Instant.now(clock));
    }
}
