package {{root}}.core.tenancy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;

import {{root}}.core.security.TenantContext;

/**
 * The tenant transaction (P51, R1): right after the connection is prepared for a transaction, the tenant's schema, role
 * and name are set with {@code SET LOCAL}, so they end with the transaction and a pooled connection returns to the pool
 * as it came: the {@code no_tenant} search path and the app login. With no tenant on the thread nothing is set and the
 * transaction stays in {@code no_tenant}, where no tenant table exists: it fails closed. The role is the {@code _ro} one
 * when the transaction is read-only.
 */
public class TenantJdbcTransactionManager extends JdbcTransactionManager {

    private final String context;

    public TenantJdbcTransactionManager(DataSource routing, TenancyProperties properties) {
        super(routing);
        this.context = properties.context();
    }

    @Override
    protected void prepareTransactionalConnection(Connection con, TransactionDefinition definition) throws SQLException {
        super.prepareTransactionalConnection(con, definition);
        Optional<String> tenant = TenantContext.current();
        if (tenant.isEmpty()) {
            return;
        }
        try (Statement statement = con.createStatement()) {
            statement.execute(TenantSql.firstStatements(tenant.get(), context, definition.isReadOnly()));
        }
    }
}
