package com.elioo.audit.store;

/**
 * A stream's head moved between this writer's read of it and its update (GUIDE §17): another writer
 * (a consumer that has lost the partition, say) appended first. The transaction rolls back; the
 * listener treats this as transient and retries, which reads the new head.
 */
public class StreamForkedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StreamForkedException(String stream) {
        super("stream_head of " + stream + " moved during the append; nothing written");
    }
}
