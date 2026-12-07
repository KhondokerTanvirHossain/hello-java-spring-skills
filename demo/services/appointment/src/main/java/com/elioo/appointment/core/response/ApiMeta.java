package com.elioo.appointment.core.response;

import java.time.Instant;

import org.slf4j.MDC;

import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.TraceIds;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Metadata on every response: when, which request (its {@code Trace-Id}, the value of the
 * {@code Trace-Id} response header), which API version, and pagination for lists.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiMeta {

    private static final String API_VERSION = "v1";
    /** When the response was made, as an Instant ({@code …Z}); a client formats it for people (decided: D1, D2). */

    private Instant timestamp;
    private String requestId;
    private String version;
    private PaginationMeta pagination;

    public static ApiMeta now() {
        return ApiMeta.builder()
            .timestamp(Instant.now())
            .requestId(requestId())
            .version(API_VERSION)
            .build();
    }

    public static ApiMeta withPagination(PaginationMeta pagination) {
        ApiMeta meta = now();
        meta.setPagination(pagination);
        return meta;
    }

    /**
     * The request's {@code Trace-Id} from the MDC (accepted: P42): IWebFilter's value, also the
     * response header, with or without a span. Outside a request, the current span's trace id; with
     * neither, a new id of the same form (32 lowercase hex), never a different kind of id.
     */
    private static String requestId() {
        String traceId = MDC.get(MDCKeys.REQUEST_TRACE_ID);
        return TraceIds.w3cOrNew(traceId != null ? traceId : MDC.get(MDCKeys.TRACE_ID));
    }
}
