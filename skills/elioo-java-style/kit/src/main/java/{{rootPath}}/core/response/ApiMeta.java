package {{root}}.core.response;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import org.slf4j.MDC;

import {{root}}.core.filters.MDCKeys;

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
    /** Timestamps are formatted for people in the service's zone; stored times stay Instant. */
    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Dhaka");

    private String timestamp;
    private String requestId;
    private String version;
    private PaginationMeta pagination;

    public static ApiMeta now() {
        return ApiMeta.builder()
            .timestamp(Instant.now().atZone(DISPLAY_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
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
