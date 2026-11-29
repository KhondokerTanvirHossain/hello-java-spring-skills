package com.elioo.appointment.core.response;

import java.time.Instant;
import java.util.Locale;

import org.springframework.http.HttpStatus;

import com.elioo.appointment.core.validation.ErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * RFC 9457 problem detail, carried inside the envelope in {@link ApiResponse#getError()}
 * (GUIDE §8, decided: D1). The members are RFC 9457's plus two extensions: {@code code}, the
 * {@code ErrorCode} name, and {@code timestamp}, the moment as an {@link Instant} (decided: D2).
 *
 * <p>{@code detail} carries ids or field names, never personal data or a submitted value (P2).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProblemDetail {

    private String type;
    private String title;
    private int status;
    private String detail;
    private String instance;
    private String code;
    private Instant timestamp;

    /**
     * Builds the problem for an error code. {@code baseUri} is the problem base URI from
     * configuration ({@code elioo.web.problem-base-uri}); {@code detail} may be null; {@code at}
     * is when the error happened.
     */
    public static ProblemDetail of(ErrorCode errorCode, String detail, String instance, String baseUri, Instant at) {
        HttpStatus status = HttpStatus.valueOf(errorCode.getHttpStatus());
        String slug = status.getReasonPhrase().toLowerCase(Locale.ROOT).replace(' ', '-');
        return ProblemDetail.builder()
            .type(baseUri + slug)
            .title(status.getReasonPhrase())
            .status(status.value())
            .detail(detail != null ? detail : errorCode.getMessage())
            .instance(instance)
            .code(errorCode.name())
            .timestamp(at)
            .build();
    }
}
