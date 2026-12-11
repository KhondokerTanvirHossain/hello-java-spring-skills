package com.elioo.appointment.core.tenancy;

import java.util.regex.Pattern;

/**
 * The names a tenant's slug and a service's context give (contract): schema {@code t_<slug>} with each {@code -}
 * an underscore, roles {@code t_<slug>__<context>_rw} and {@code _ro}. A slug is at most 31 and a context at most 25
 * characters, so the longest role is 63 bytes, Postgres' limit. The names end up in SQL identifiers, so one built
 * from text outside those forms is refused.
 */
public final class TenantNames {

    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final Pattern CONTEXT = Pattern.compile("^[a-z][a-z0-9_]{0,24}$");

    private TenantNames() {
    }

    /** The tenant's schema: {@code t_} and the slug with {@code -} turned into {@code _}. */
    public static String schema(String slug) {
        requireSlug(slug);
        return "t_" + slug.replace('-', '_');
    }

    /** The tenant's role for a service context: {@code t_<slug>__<context>_rw}, or {@code _ro} when read-only. */
    public static String role(String slug, String context, boolean readOnly) {
        requireSlug(slug);
        if (context == null || !CONTEXT.matcher(context).matches()) {
            throw new IllegalArgumentException("A context is [a-z][a-z0-9_]{0,24}");
        }
        return schema(slug) + "__" + context + (readOnly ? "_ro" : "_rw");
    }

    private static void requireSlug(String slug) {
        if (slug == null || !SLUG.matcher(slug).matches()) {
            throw new IllegalArgumentException("A tenant slug is [a-z][a-z0-9-]{1,30}");
        }
    }
}
