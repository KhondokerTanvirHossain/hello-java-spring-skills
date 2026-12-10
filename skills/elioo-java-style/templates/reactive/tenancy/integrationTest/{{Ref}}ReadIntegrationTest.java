package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.core.security.TenantContext;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.tenancy.TenancySql;
import {{root}}.{{feature}}.application.port.out.{{Ref}}ReadPort;
import {{root}}.{{feature}}.application.port.out.dto.{{Ref}}View;

import io.r2dbc.spi.R2dbcException;
import reactor.core.publisher.Mono;

/**
 * Reference data under tenancy (GUIDE §10, P51): {@code ref.{{ref_table}}} is one table for every tenant, read through
 * the tenant's own transaction (its role reads {@code ref} through {@code ref_reader}) and written only by an import
 * job ({@code ref_writer}), never by the service. The row is seeded as {@code ref_writer}, through the tests' own
 * superuser connection.
 */
@DisplayName("{{Ref}} reference data, read in a tenant transaction")
class {{Ref}}ReadIntegrationTest extends AbstractIntegrationTest {

    private static final String CODE = "REF-100";
    private static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired
    private {{Ref}}ReadPort port;

    @Autowired
    private ReactiveTransactionManager transactions;

    @BeforeEach
    @AfterEach
    void emptyRefTable() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            statement.execute("SET ROLE ref_writer");
            statement.execute("DELETE FROM ref.{{ref_table}}");
        }
    }

    /** As the import job does: the superuser connection takes the role {@code ref_writer} for the insert. */
    private UUID seed() throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection superuser = TenancySql.superuser(null); Statement role = superuser.createStatement()) {
            role.execute("SET ROLE ref_writer");
            try (PreparedStatement insert = superuser.prepareStatement(
                    "INSERT INTO ref.{{ref_table}} (id, code, label) VALUES (?, ?, 'Example')")) {
                insert.setObject(1, id);
                insert.setString(2, CODE);
                insert.executeUpdate();
            }
        }
        return id;
    }

    private <T> T inTransactionOf(String tenant, Mono<T> work) {
        return TransactionalOperator.create(transactions).transactional(work)
                .contextWrite(TenantContext.with(tenant))
                .block(WAIT);
    }

    private static String sqlState(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof R2dbcException)) {
            cause = cause.getCause();
        }
        assertThat(cause).as("an R2dbcException in the cause chain").isNotNull();
        return ((R2dbcException) cause).getSqlState();
    }

    @Test
    @DisplayName("a row seeded by the import job is read inside alpha's transaction")
    void readsRefInsideTenantTransaction() throws SQLException {
        UUID id = seed();

        {{Ref}}View found = inTransactionOf("alpha", port.findByCode(CODE));

        assertThat(found.id()).isEqualTo(id);
        assertThat(found.code()).isEqualTo(CODE);
        assertThat(found.label()).isEqualTo("Example");
        assertThat(inTransactionOf("alpha", port.findByCode("NO-SUCH-CODE"))).isNull();
    }

    @Test
    @DisplayName("alpha and beta read the same row: ref is one table for every tenant")
    void sameRefRowForEveryTenant() throws SQLException {
        UUID id = seed();

        {{Ref}}View alpha = inTransactionOf("alpha", port.findByCode(CODE));
        {{Ref}}View beta = inTransactionOf("beta", port.findByCode(CODE));

        assertThat(alpha.id()).isEqualTo(id);
        assertThat(beta).isEqualTo(alpha);
    }

    @Test
    @DisplayName("a write through the application's pool is refused: a tenant role only reads ref (42501)")
    void refWriteIsDenied() {
        Throwable failure = catchThrowable(() -> inTransactionOf("alpha", databaseClient
                .sql("INSERT INTO ref.{{ref_table}} (id, code, label) VALUES (:id, 'REF-DENIED', 'Denied')")
                .bind("id", UUID.randomUUID()).fetch().rowsUpdated()));

        assertThat(sqlState(failure)).isEqualTo("42501");
    }
}
