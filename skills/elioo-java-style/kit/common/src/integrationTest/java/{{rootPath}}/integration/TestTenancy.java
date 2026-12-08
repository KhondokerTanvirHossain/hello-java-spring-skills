package {{root}}.integration;

import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The seam through which a tenancy service's integration tests reach tenants (P51, R14). The base kit's is inert: a
 * service without tenancy has none to register. The tenancy layer replaces this file with one that points the
 * tenant directory at a file ({@code tenancy/test-tenants.json}), so no test needs a broker to be ready.
 */
public final class TestTenancy {

    private TestTenancy() {
    }

    /** Called by {@code AbstractIntegrationTest}'s dynamic properties; registers nothing without tenancy. */
    public static void properties(DynamicPropertyRegistry registry) {
    }
}
