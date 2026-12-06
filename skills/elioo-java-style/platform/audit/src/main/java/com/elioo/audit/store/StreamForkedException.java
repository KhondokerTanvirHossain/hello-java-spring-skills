package com.elioo.audit.store;

import org.springframework.dao.OptimisticLockingFailureException;

/**
 * A stream's head moved between this writer's read of it and its update (GUIDE §17): another writer
 * (a consumer that has lost the partition, say) appended first. The transaction rolls back. The
 * head's {@code where last_hash = ?} is an optimistic lock, so this is Spring's optimistic-locking
 * failure, a {@code TransientDataAccessException}: the listener retries in place, and the retry, a new
 * transaction, reads the new head.
 */
public class StreamForkedException extends OptimisticLockingFailureException {

    private static final long serialVersionUID = 1L;

    public StreamForkedException(String stream) {
        super("stream_head of " + stream + " moved during the append; nothing written");
    }
}
