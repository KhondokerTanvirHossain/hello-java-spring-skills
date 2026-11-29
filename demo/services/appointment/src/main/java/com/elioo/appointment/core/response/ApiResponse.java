package com.elioo.appointment.core.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The one response envelope (GUIDE §8, decided: D1). Success carries {@code data}; failure
 * carries an RFC 9457 {@link ProblemDetail} in {@code error}. Both carry {@link ApiMeta}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiResponse<T> {

    private boolean success;
    private int status;
    private String message;
    private T data;
    private ProblemDetail error;
    private ApiMeta meta;

    public static <T> ApiResponse<T> ok(T data, String message) {
        return ApiResponse.<T>builder()
            .success(true)
            .status(200)
            .message(message)
            .data(data)
            .meta(ApiMeta.now())
            .build();
    }

    public static <T> ApiResponse<T> ok(T data, String message, PaginationMeta pagination) {
        return ApiResponse.<T>builder()
            .success(true)
            .status(200)
            .message(message)
            .data(data)
            .meta(ApiMeta.withPagination(pagination))
            .build();
    }

    public static <T> ApiResponse<T> created(T data, String message) {
        return ApiResponse.<T>builder()
            .success(true)
            .status(201)
            .message(message)
            .data(data)
            .meta(ApiMeta.now())
            .build();
    }

    public static <T> ApiResponse<T> error(ProblemDetail problem) {
        return ApiResponse.<T>builder()
            .success(false)
            .status(problem.getStatus())
            .error(problem)
            .meta(ApiMeta.now())
            .build();
    }
}
