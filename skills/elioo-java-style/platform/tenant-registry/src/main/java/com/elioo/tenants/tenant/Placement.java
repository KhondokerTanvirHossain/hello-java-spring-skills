package com.elioo.tenants.tenant;

/** Where a tenant's data of one bounded context lives: the database alias and the schema ({@code t_<slug>}). */
public record Placement(String database, String schema) {
}
