package com.elioo.appointment.core.messaging;

/**
 * The headers on every event (spec §5.1): CloudEvents attributes in Kafka binary mode, the content
 * type, and the request's trace context (spec §5.5).
 */
public final class CloudEventHeaders {

    /** Always {@code 1.0}. */
    public static final String SPEC_VERSION = "ce_specversion";
    /** A UUID per event, the outbox row's id. */
    public static final String ID = "ce_id";
    /** {@code <service>.<entity>.<change>}. */
    public static final String TYPE = "ce_type";
    /** {@code /<service>}. */
    public static final String SOURCE = "ce_source";
    /** When the change happened, an ISO-8601 instant. */
    public static final String TIME = "ce_time";
    /** {@code application/json}. */
    public static final String CONTENT_TYPE = "content-type";
    /** The request's W3C trace context: the consumer's spans and log lines join the request's trace. */
    public static final String TRACEPARENT = "traceparent";
    /** The request's W3C baggage ({@code userId}, P42). */
    public static final String BAGGAGE = "baggage";

    private CloudEventHeaders() {
    }
}
