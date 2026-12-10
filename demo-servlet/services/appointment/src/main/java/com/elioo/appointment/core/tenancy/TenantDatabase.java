package com.elioo.appointment.core.tenancy;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * One database the service connects to, by alias ({@code elioo.tenancy.databases.<alias>.*}): the login is the service's
 * own app login, never a tenant's. The pool is sized on purpose (P36): near the database server's cores x 2 for this
 * service's share, with every replica of every service on the database kept under {@code max_connections}.
 *
 * @param jdbcUrl     the JDBC URL of the servlet stack
 * @param r2dbcUrl    the R2DBC URL of the reactive stack
 * @param username    the app login ({@code app_<service>})
 * @param password    its password
 * @param maxPoolSize the most connections this service's pool for the database holds, one or more
 */
public record TenantDatabase(@NotBlank String jdbcUrl, String r2dbcUrl, @NotBlank String username, String password,
        @NotNull @Min(1) Integer maxPoolSize) {

    /** Never the password (D17, P32). */
    @Override
    public String toString() {
        return "TenantDatabase[maxPoolSize=" + maxPoolSize + "]";
    }
}
