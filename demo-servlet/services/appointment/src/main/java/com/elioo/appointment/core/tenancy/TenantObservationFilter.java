package com.elioo.appointment.core.tenancy;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationFilter;

/**
 * Adds the low-cardinality tag {@code tenant} (P51) to the observations {@code elioo.tenancy.tenant-tagged-metrics}
 * lists, and to no other: a tag on every meter would multiply every series by the number of tenants. The value is the
 * tenant's slug, or {@code none} for a request with no tenant, with a tenant the directory does not hold, or with a
 * service token (R5): a tenant claim is signed, but an id this service has never heard of must not become a series.
 * The tag is always present on a listed observation, so the meter's tag keys never differ.
 *
 * <p>The tenant is the one {@code CallerContextFilter} put on the server observation as {@code tenant.id}, a
 * high-cardinality key that becomes a span attribute and never a tag; this filter reads it at the end of the
 * observation, when the tenant context is long closed.
 */
public final class TenantObservationFilter implements ObservationFilter {

    /** The tag. */
    public static final String TENANT_TAG = "tenant";
    /** The tag's value when there is no tenant. */
    public static final String NONE = "none";
    /** The key {@code CallerContextFilter} writes on the server observation. */
    static final String SPAN_TENANT_ID = "tenant.id";

    private final TenantDirectory directory;
    private final TenancyProperties properties;

    public TenantObservationFilter(TenantDirectory directory, TenancyProperties properties) {
        this.directory = directory;
        this.properties = properties;
    }

    @Override
    public Observation.Context map(Observation.Context context) {
        if (!properties.tenantTaggedMetrics().contains(context.getName())) {
            return context;
        }
        KeyValue tenant = context.getHighCardinalityKeyValue(SPAN_TENANT_ID);
        String slug = tenant != null && directory.find(tenant.getValue()).isPresent() ? tenant.getValue() : NONE;
        return context.addLowCardinalityKeyValue(KeyValue.of(TENANT_TAG, slug));
    }
}
