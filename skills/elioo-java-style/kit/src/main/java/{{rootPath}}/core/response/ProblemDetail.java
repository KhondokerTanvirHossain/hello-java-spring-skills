package {{root}}.core.response;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import org.springframework.http.HttpStatus;

import {{root}}.core.validation.ErrorCode;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * RFC 7807 problem detail, carried in {@link ApiResponse#getError()}.
 *
 * <p>{@code detail} carries ids or field names, never personal data (GUIDE §8, P2).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProblemDetail {

    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Dhaka");

    private String type;
    private String title;
    private int status;
    private String detail;
    private String instance;
    private String code;
    private String timestamp;

    /**
     * Builds the problem for an error code. {@code baseUri} is the problem base URI from
     * configuration ({@code elioo.web.problem-base-uri}); {@code detail} may be null.
     */
    public static ProblemDetail of(ErrorCode errorCode, String detail, String instance, String baseUri) {
        HttpStatus status = HttpStatus.valueOf(errorCode.getHttpStatus());
        String slug = status.getReasonPhrase().toLowerCase(Locale.ROOT).replace(' ', '-');
        return ProblemDetail.builder()
            .type(baseUri + slug)
            .title(status.getReasonPhrase())
            .status(status.value())
            .detail(detail != null ? detail : errorCode.getMessage())
            .instance(instance)
            .code(errorCode.name())
            .timestamp(Instant.now().atZone(DISPLAY_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .build();
    }
}
