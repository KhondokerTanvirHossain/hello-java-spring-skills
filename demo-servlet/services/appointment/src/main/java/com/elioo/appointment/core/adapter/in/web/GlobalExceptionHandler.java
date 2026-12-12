package com.elioo.appointment.core.adapter.in.web;

import java.time.Clock;
import java.time.Instant;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.ProblemDetail;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;

/**
 * The one exception handler for the whole root package (GUIDE §8).
 *
 * <p>No package restriction on the advice: a routing error (no route, wrong method) has no handler, and an
 * advice restricted to packages is skipped for it, so Spring's default body would answer.
 *
 * <p>Logs WARN for 4xx and ERROR for 5xx with path, status and code only: never the exception
 * message (P2) and never the stack trace, which was logged once where the cause was caught (P9).
 * Details in the response carry field names and ids, never submitted values. An error raised in a
 * filter never reaches this advice: {@link LastResortErrorHandler} answers it.
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    private final Clock clock;
    private final String problemBaseUri;

    public GlobalExceptionHandler(Clock clock,
            @Value("${elioo.web.problem-base-uri:https://api.eliooo.org/errors/}") String problemBaseUri) {
        this.clock = clock;
        this.problemBaseUri = problemBaseUri;
    }

    @ExceptionHandler(AppException.class)
    public ResponseEntity<ApiResponse<Void>> handleAppException(AppException ex, HttpServletRequest request) {
        return respond(ex.getErrorCode(), ex.getDetails(), request);
    }

    /** Bean Validation on a {@code @Valid} body: the detail lists the fields, never their values. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleBindException(MethodArgumentNotValidException ex,
                                                                HttpServletRequest request) {
        String fields = ex.getFieldErrors().stream()
            .map(FieldError::getField)
            .distinct()
            .collect(Collectors.joining(", "));
        return respond(ErrorCode.FIELD_INVALID, "Invalid fields: " + fields, request);
    }

    /**
     * Bean Validation on a handler parameter ({@code @RequestParam @Min(1) int count}): the detail lists
     * the parameters as the client sent them, never their values.
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodValidation(HandlerMethodValidationException ex,
                                                                    HttpServletRequest request) {
        String names = ex.getParameterValidationResults().stream()
            .map(result -> requestName(result.getMethodParameter()))
            .distinct()
            .collect(Collectors.joining(", "));
        return respond(ErrorCode.FIELD_INVALID, "Invalid fields: " + names, request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex,
                                                                      HttpServletRequest request) {
        String fields = ex.getConstraintViolations().stream()
            .map(violation -> violation.getPropertyPath().toString())
            .distinct()
            .collect(Collectors.joining(", "));
        return respond(ErrorCode.FIELD_INVALID, "Invalid fields: " + fields, request);
    }

    /**
     * No database connection (a pool with none free, a database that is down) or no transaction
     * start: 500 {@code DATABASE_ERROR}, whichever layer met it first (accepted: P38). Nothing else
     * logged it, so this logs it once, with the exception; the body carries the code's own text and
     * never the driver's or the pool's.
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<ApiResponse<Void>> handleDatabaseUnavailable(Exception ex, HttpServletRequest request) {
        String path = request.getRequestURI();
        log.error("Database unavailable at {}: {}", path, ErrorCodes.of(ex), ex);
        ProblemDetail problem = ProblemDetail.of(ErrorCode.DATABASE_ERROR, null, path, problemBaseUri,
            Instant.now(clock));
        return json(ResponseEntity.status(problem.getStatus()), problem);
    }

    /**
     * Unreadable body, wrong parameter type, missing header, parameter or part. A 5xx binding error
     * (a missing path variable: the route and the method disagree) is not the client's fault and
     * keeps its status, as {@code HTTP_500}.
     */
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
        ServletRequestBindingException.class, MissingServletRequestPartException.class})
    public ResponseEntity<ApiResponse<Void>> handleInput(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse errorResponse && errorResponse.getStatusCode().is5xxServerError()) {
            return respondStatus(errorResponse, request);
        }
        return respond(ErrorCode.REQUEST_INVALID, null, request);
    }

    /**
     * Spring's own status errors (no route: 404, wrong method: 405, unsupported media type: 415,
     * a {@code ResponseStatusException}) keep their status, and their headers ({@code Allow}, {@code Accept}).
     */
    @ExceptionHandler({NoResourceFoundException.class, HttpRequestMethodNotSupportedException.class,
        HttpMediaTypeNotSupportedException.class, ErrorResponseException.class})
    public ResponseEntity<ApiResponse<Void>> handleStatus(Exception ex, HttpServletRequest request) {
        return respondStatus((ErrorResponse) ex, request);
    }

    /**
     * Last resort: an exception no layer caught or wrapped. Nothing else logged it, so this is
     * the one place that logs it with its stack trace; the fix is to catch it where it starts.
     * Any other Spring client error (4xx) keeps its status, as above.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse errorResponse && errorResponse.getStatusCode().is4xxClientError()) {
            return respondStatus(errorResponse, request);
        }
        log.error("Unhandled error at {}: {}", request.getRequestURI(), ErrorCodes.of(ex), ex);
        ProblemDetail problem = ProblemDetail.of(ErrorCode.INTERNAL_ERROR, null, request.getRequestURI(), problemBaseUri,
            Instant.now(clock));
        return json(ResponseEntity.status(problem.getStatus()), problem);
    }

    private ResponseEntity<ApiResponse<Void>> respondStatus(ErrorResponse errorResponse, HttpServletRequest request) {
        HttpStatusCode statusCode = errorResponse.getStatusCode();
        int status = statusCode.value();
        String path = request.getRequestURI();
        log.warn("Request refused at {}: {}", path, status);
        ProblemDetail problem = ProblemDetail.builder()
            .type(problemBaseUri + "http-" + status)
            .title(statusCode.toString())
            .status(status)
            .instance(path)
            .code("HTTP_" + status)
            .timestamp(Instant.now(clock))
            .build();
        // Spring's own response headers for this status (Allow, Accept), never the request's; never logged.
        HttpHeaders responseHeaders = errorResponse.getHeaders();
        return json(ResponseEntity.status(status).headers(responseHeaders), problem);
    }

    /** The name the client sent: the annotation's, or the Java parameter's when it gives none. */
    private static String requestName(MethodParameter parameter) {
        String name = "";
        RequestParam param = parameter.getParameterAnnotation(RequestParam.class);
        PathVariable path = parameter.getParameterAnnotation(PathVariable.class);
        RequestHeader header = parameter.getParameterAnnotation(RequestHeader.class);
        if (param != null) {
            name = param.name().isEmpty() ? param.value() : param.name();
        } else if (path != null) {
            name = path.name().isEmpty() ? path.value() : path.name();
        } else if (header != null) {
            name = header.name().isEmpty() ? header.value() : header.name();
        }
        if (name.isEmpty()) {
            parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
            name = String.valueOf(parameter.getParameterName());
        }
        return name;
    }

    private ResponseEntity<ApiResponse<Void>> respond(ErrorCode errorCode, String detail, HttpServletRequest request) {
        String path = request.getRequestURI();
        int status = errorCode.getHttpStatus();
        if (status >= 500) {
            log.error("Application error at {}: {} {}", path, status, errorCode.name());
        } else {
            log.warn("Application error at {}: {} {}", path, status, errorCode.name());
        }
        ProblemDetail problem = ProblemDetail.of(errorCode, detail, path, problemBaseUri, Instant.now(clock));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (errorCode.getRetryAfterSeconds() > 0) {
            response.header(HttpHeaders.RETRY_AFTER, String.valueOf(errorCode.getRetryAfterSeconds()));
        }
        return json(response, problem);
    }

    /**
     * The envelope is JSON whatever the request's {@code Accept} says. Without the content type set
     * here, a client asking for HTML gets no error body Spring can write; Spring then sends the
     * error to {@code /error}, which the security chain denies, so the client would get 401 or 403
     * instead of the real status.
     */
    private static ResponseEntity<ApiResponse<Void>> json(ResponseEntity.BodyBuilder response, ProblemDetail problem) {
        return response.contentType(MediaType.APPLICATION_JSON).body(ApiResponse.error(problem));
    }
}
