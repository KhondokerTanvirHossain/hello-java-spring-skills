package com.elioo.appointment.core.tenancy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.AppException;

/**
 * The tenant transaction (P51, R1): right after the connection is prepared for a transaction, the tenant's schema, role
 * and name are set with {@code SET LOCAL}, so they end with the transaction and a pooled connection returns to the pool
 * as it came: the {@code no_tenant} search path and the app login. With no tenant on the thread nothing is set and the
 * transaction stays in {@code no_tenant}, where no tenant table exists: it fails closed. The role is the {@code _ro} one
 * when the transaction is read-only.
 *
 * <p>Two guards. A transaction belongs to the tenant it began for: any {@code @Transactional} entry (a join or a new
 * transaction) that sees a different tenant on the thread, or a tenant where there was none or none where there was one,
 * is refused with {@link IllegalTransactionStateException}, so code that believes it is beta never runs in alpha's
 * session. And a tenant the routing {@link DataSource} cannot place is {@code TENANT_NOT_READY} (503), not the
 * {@code DATABASE_ERROR} Spring would make of it while beginning the transaction.
 */
public class TenantJdbcTransactionManager extends JdbcTransactionManager {

    /** The tenant each active transaction began for; {@link #NO_TENANT} for none. Keyed by the transaction's connection holder. */
    private final Map<ConnectionHolder, String> tenants = new ConcurrentHashMap<>();
    private static final String NO_TENANT = "";

    private final String context;

    public TenantJdbcTransactionManager(DataSource routing, TenancyProperties properties) {
        super(routing);
        this.context = properties.context();
    }

    @Override
    protected Object doGetTransaction() {
        Object transaction = super.doGetTransaction();
        ConnectionHolder holder = boundHolder();
        String began = holder == null ? null : tenants.get(holder);
        if (began != null && !began.equals(currentTenant())) {
            throw new IllegalTransactionStateException("The tenant changed inside a transaction");
        }
        return transaction;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        try {
            super.doBegin(transaction, definition);
        } catch (CannotCreateTransactionException e) {
            if (e.getCause() instanceof AppException app) {
                throw app;
            }
            throw e;
        }
        tenants.put(boundHolder(), currentTenant());
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        ConnectionHolder holder = boundHolder();
        if (holder != null) {
            tenants.remove(holder);
        }
        super.doCleanupAfterCompletion(transaction);
    }

    private ConnectionHolder boundHolder() {
        return (ConnectionHolder) TransactionSynchronizationManager.getResource(obtainDataSource());
    }

    private static String currentTenant() {
        return TenantContext.current().orElse(NO_TENANT);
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
