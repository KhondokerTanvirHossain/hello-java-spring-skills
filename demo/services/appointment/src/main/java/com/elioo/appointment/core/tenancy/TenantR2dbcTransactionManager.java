package com.elioo.appointment.core.tenancy;

import org.springframework.r2dbc.connection.ConnectionHolder;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.ReactiveTransaction;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.util.exception.AppException;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.Result;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The tenant transaction (P51, R1), on R2DBC: right after the connection is prepared for a transaction, the tenant's
 * schema, role and name are set with {@code SET LOCAL}, so they end with the transaction and a pooled connection returns
 * to the pool as it came: the {@code no_tenant} search path and the app login. The tenant is the one in the subscriber's
 * Reactor context ({@link TenantContext#current()}), never the thread's alone, so a chain that hops threads keeps it. With
 * no tenant nothing is set and the transaction stays in {@code no_tenant}, where no tenant table exists: it fails
 * closed. The role is the {@code _ro} one when the definition is read-only; Spring sets no per-transaction read-only
 * role on R2DBC, so this is the read-only switch.
 *
 * <p>Two guards. A transaction belongs to the tenant it began for: any transactional entry (a join or a new
 * transaction) that sees a different tenant, or a tenant where there was none or none where there was one, is refused
 * with {@link IllegalTransactionStateException}, so code that believes it is beta never runs in alpha's session. The
 * entry is checked by {@link #guarded()}, the manager the service's transactions use: a join runs no hook of this class
 * that could read the Reactor context. And a tenant the routing {@link ConnectionFactory} cannot place is
 * {@code TENANT_NOT_READY} (503), not the {@code DATABASE_ERROR} Spring would make of it while beginning the transaction.
 */
public class TenantR2dbcTransactionManager extends R2dbcTransactionManager {

    /** The tenant recorded for no tenant. */
    private static final String NO_TENANT = "";

    private final String context;

    public TenantR2dbcTransactionManager(ConnectionFactory routing, TenancyProperties properties) {
        super(routing);
        this.context = properties.context();
    }

    /** This manager behind the check that refuses a tenant change on every transactional entry: the service's manager. */
    public ReactiveTransactionManager guarded() {
        return new Guarded(this);
    }

    @Override
    protected Mono<Void> doBegin(TransactionSynchronizationManager synchronizationManager, Object transaction,
            TransactionDefinition definition) {
        return super.doBegin(synchronizationManager, transaction, definition)
                .onErrorMap(CannotCreateTransactionException.class,
                        e -> e.getCause() instanceof AppException app ? app : e)
                .then(currentTenant())
                .doOnNext(tenant -> {
                    // A savepoint (NESTED) keeps the transaction's connection, and its tenant is recorded already.
                    BeganFor key = new BeganFor(holder(synchronizationManager));
                    if (!synchronizationManager.hasResource(key)) {
                        synchronizationManager.bindResource(key, tenant);
                    }
                })
                .then();
    }

    @Override
    protected Mono<Void> doCleanupAfterCompletion(TransactionSynchronizationManager synchronizationManager,
            Object transaction) {
        return Mono.defer(() -> {
            ConnectionHolder holder = holder(synchronizationManager);
            return super.doCleanupAfterCompletion(synchronizationManager, transaction).then(Mono.<Void>fromRunnable(() -> {
                // The connection is released (not a savepoint's release): its transaction is over.
                if (holder != null && synchronizationManager.getResource(obtainConnectionFactory()) != holder) {
                    synchronizationManager.unbindResourceIfPossible(new BeganFor(holder));
                }
            }));
        });
    }

    @Override
    protected Mono<Void> prepareTransactionalConnection(Connection con, TransactionDefinition definition) {
        return super.prepareTransactionalConnection(con, definition)
                .then(TenantContext.current())
                .flatMap(tenant -> tenant
                        .map(slug -> Flux.from(con.createStatement(
                                        TenantSql.firstStatements(slug, context, definition.isReadOnly())).execute())
                                .flatMap(Result::getRowsUpdated)
                                .then())
                        .orElseGet(Mono::empty));
    }

    /** Fails when a transaction is active in the subscriber's context and began for another tenant than the current one. */
    Mono<Void> refuseTenantChange() {
        return TransactionSynchronizationManager.forCurrentTransaction()
                .onErrorResume(NoTransactionException.class, none -> Mono.empty())
                .flatMap(sync -> Mono.justOrEmpty((String) sync.getResource(new BeganFor(holder(sync)))))
                .zipWith(currentTenant())
                .flatMap(began -> began.getT1().equals(began.getT2())
                        ? Mono.<Void>empty()
                        : Mono.error(new IllegalTransactionStateException("The tenant changed inside a transaction")));
    }

    private ConnectionHolder holder(TransactionSynchronizationManager synchronizationManager) {
        return (ConnectionHolder) synchronizationManager.getResource(obtainConnectionFactory());
    }

    private static Mono<String> currentTenant() {
        return TenantContext.current().map(tenant -> tenant.orElse(NO_TENANT));
    }

    /** The resource key of the tenant a transaction began for: its connection holder, one per transaction. */
    private record BeganFor(ConnectionHolder holder) {
    }

    /** The manager, entered through {@link #refuseTenantChange()}. */
    private static final class Guarded implements ReactiveTransactionManager {

        private final TenantR2dbcTransactionManager manager;

        Guarded(TenantR2dbcTransactionManager manager) {
            this.manager = manager;
        }

        @Override
        public Mono<ReactiveTransaction> getReactiveTransaction(TransactionDefinition definition) {
            return manager.refuseTenantChange().then(manager.getReactiveTransaction(definition));
        }

        @Override
        public Mono<Void> commit(ReactiveTransaction transaction) {
            return manager.commit(transaction);
        }

        @Override
        public Mono<Void> rollback(ReactiveTransaction transaction) {
            return manager.rollback(transaction);
        }
    }
}
