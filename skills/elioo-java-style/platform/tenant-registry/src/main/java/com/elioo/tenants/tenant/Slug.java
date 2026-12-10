package com.elioo.tenants.tenant;

import java.util.regex.Pattern;

/**
 * A tenant's slug and every name built from it. A slug is 2 to 31 characters, starts with a letter, has no double
 * hyphen and does not end in one, so two slugs never give one schema name ({@code -} becomes {@code _}) and a role
 * name {@code t_<slug>__<context>_rw} fits Postgres' 63 bytes with a context of up to 25 characters. Postgres
 * truncates a longer identifier silently, so nothing here ever builds one.
 */
public final class Slug {

    public static final Pattern PATTERN = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");

    private Slug() {
    }

    /** True when the text is a slug. */
    public static boolean valid(String slug) {
        return slug != null && PATTERN.matcher(slug).matches() && !slug.contains("--") && !slug.endsWith("-");
    }

    /** The tenant's schema: {@code t_} and the slug with its hyphens as underscores. */
    public static String schema(String slug) {
        return "t_" + slug.replace('-', '_');
    }

    /** The tenant's role for one context: {@code t_<slug>__<context>_rw} or {@code _ro}. */
    public static String role(String slug, String context, boolean readOnly) {
        return schema(slug) + "__" + context + (readOnly ? "_ro" : "_rw");
    }

    /** The tenant's Keycloak realm. */
    public static String realm(String prefix, String slug) {
        return prefix + slug;
    }

    /** The tenant's API client id. */
    public static String apiClientId(String slug) {
        return "api-" + slug;
    }
}
