package {{root}}.integration;

import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The tenancy layer's version of the seam (P51, R14, R13: it replaces the base kit's inert file). The tenant
 * directory reads {@code tenancy/test-tenants.json} instead of {@code platform.tenant.v1}: readiness comes up from
 * the file, and the tenants alpha, beta, north-clinic and delta (active), gamma (suspended) and omega
 * (provisioning) exist for every test. Dynamic properties outrank {@code tenancy.properties}.
 */
public final class TestTenancy {

    private TestTenancy() {
    }

    /** Called by {@code AbstractIntegrationTest}'s dynamic properties. */
    public static void properties(DynamicPropertyRegistry registry) {
        registry.add("elioo.tenancy.directory.source", () -> "file");
        registry.add("elioo.tenancy.directory.file", () -> "classpath:tenancy/test-tenants.json");
    }
}
