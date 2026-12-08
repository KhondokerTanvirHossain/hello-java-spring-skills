package com.elioo.audit.adapter.in.messaging;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Optional;
import java.util.regex.Pattern;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

import com.elioo.audit.ingest.InvalidAuditRecordException;

/**
 * The tenant a record belongs to (T§5.7, R7): its {@code tenant-id} header, written by the tenant-aware
 * kit. A record with the header is a tenant's record, whether tenancy is switched on in this service or
 * not: it is chained in the tenant's own stream {@code <slug>/<topic>:<partition>}. A record without it
 * keeps the stream and the null tenant it had before tenancy. A header that is not a slug is an invalid
 * record, quarantined like any other; so is a repeated header, which names no one tenant. Here, in the inbound messaging
 * adapter, with the other readers of a Kafka record: the architecture rules keep Kafka types out of {@code ingest}.
 */
public final class TenantHeader {

    /** The Kafka header the kit sets from the request's tenant. */
    public static final String NAME = "tenant-id";
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,30}$");
    private static final String REFUSED = "tenant-id: not a tenant";

    private TenantHeader() {
    }

    /**
     * The record's tenant.
     *
     * @return empty when the record has no {@code tenant-id} header
     * @throws InvalidAuditRecordException the header is repeated, not UTF-8, or not a tenant slug
     */
    public static Optional<String> of(ConsumerRecord<?, ?> record) {
        Iterator<Header> headers = record.headers().headers(NAME).iterator();
        if (!headers.hasNext()) {
            return Optional.empty();
        }
        Header header = headers.next();
        if (headers.hasNext() || header.value() == null) {
            throw new InvalidAuditRecordException(REFUSED);
        }
        String value;
        try {
            value = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(header.value()))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new InvalidAuditRecordException(REFUSED);
        }
        if (!SLUG.matcher(value).matches()) {
            throw new InvalidAuditRecordException(REFUSED);
        }
        return Optional.of(value);
    }

    /** {@code <slug>/<base>} for a tenant's record, else {@code base}. */
    public static String stream(String baseStream, Optional<String> tenant) {
        return tenant.map(slug -> slug + "/" + baseStream).orElse(baseStream);
    }
}
