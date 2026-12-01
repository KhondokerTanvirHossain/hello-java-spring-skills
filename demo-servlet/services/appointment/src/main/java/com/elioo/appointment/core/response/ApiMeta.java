package com.elioo.appointment.core.response;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.MDC;

import com.elioo.appointment.core.filters.MDCKeys;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Metadata on every response: when, which request (the trace id the filter put in the MDC),
 * which API version, and pagination for lists.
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

    private static String requestId() {
        String traceId = MDC.get(MDCKeys.TRACE_ID);
        if (traceId != null && !traceId.isBlank()) {
            return traceId;
        }
        return "req_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
