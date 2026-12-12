## 8. Errors and responses

One exception type, one catalogue, one handler, one envelope.

### Throw

`new AppException(ErrorCode.X)`, `new AppException(ErrorCode.X, detail)` or
`new AppException(ErrorCode.X, detail, cause)`. The code carries its HTTP status. Business
errors are never another exception type, never `ResponseStatusException`, never a status set
by hand.

```java
@Getter
public class AppException extends RuntimeException {

    private final ErrorCode errorCode;
    private final String details;

    public AppException(ErrorCode errorCode) { … }
    public AppException(ErrorCode errorCode, String details) { … }
    public AppException(ErrorCode errorCode, String details, Throwable cause) { … }

    public int getHttpStatus() {
        return errorCode.getHttpStatus();
    }
}
```

**Details carry ids, never personal data.** `"Patient not found"` or
`"patientId=3f9c…"`; never `"User not found with username: " + username`. The detail can
reach the response. Log the masked value yourself at the throw site (§7). A unit test on the
handler asserts the detail never contains the input identity.

### Catalogue

One enum, `core/validation/ErrorCode`: UPPER_SNAKE_CASE, domain-prefixed, each constant
with its HTTP status and a default message free of personal data. The kit's codes, with the
example slice's block (every code the `vitalsign` samples throw):

```java
@Getter
public enum ErrorCode {

    FIELD_REQUIRED(400, "Field is required"),
    FIELD_INVALID(400, "Field has invalid value"),
    REQUEST_INVALID(400, "Request could not be read"),
    AUTH_REQUIRED(401, "Authentication required"),
    AUTH_FORBIDDEN(403, "Access denied"),
    TENANT_SUSPENDED(403, "Tenant is suspended"),
    TENANT_MODE_MISMATCH(403, "This tenant does not use this access mode"),
    NOT_FOUND(404, "Resource not found"),
    CONFLICT(409, "Conflicts with existing data"),
    IDEMPOTENCY_IN_PROGRESS(409, "A request with this Idempotency-Key is still running; retry later"),
    IDEMPOTENCY_KEY_REUSED(422, "This Idempotency-Key was used for a different request"),

    // vitalsign
    PATIENT_NOT_FOUND(404, "Patient not found"),
    VITAL_SIGN_NOT_FOUND(404, "Vital sign not found"),
    VITAL_SIGN_VALUE_INVALID(400, "Value must be positive and at most the type's maximum"),

    FEATURE_DISABLED(503, "Temporarily unavailable"),
    DOWNSTREAM_UNAVAILABLE(503, "A dependent service is unavailable"),
    TENANT_NOT_READY(503, "Tenant is not ready yet; retry shortly", 5),
    DATABASE_ERROR(500, "Database operation failed"),
    INTERNAL_ERROR(500, "Unexpected error");

    private final int httpStatus;
    private final String message;
    /** Seconds a client should wait before it retries, sent as {@code Retry-After}; 0 means none. */
    private final int retryAfterSeconds;

    ErrorCode(int httpStatus, String message) { this(httpStatus, message, 0); }
    ErrorCode(int httpStatus, String message, int retryAfterSeconds) { … }
}
```

In a multi-module repo `ErrorCode` is an interface in `core-commons` and each service has its
own enum (§3).

`FEATURE_DISABLED` is the kit's: the route gate answers it for a released route whose flag is
off (§15). A route that is not released yet answers the no-route `HTTP_404` instead, never a code
of its own.

`IDEMPOTENCY_IN_PROGRESS` and `IDEMPOTENCY_KEY_REUSED` are the kit's too, answered for a marked
endpoint (§6, §9; accepted: P44): the first when a retry waited 5 s for the same key's first
request and it still runs (the client retries later), the second when the key arrives with
another request. Neither is a `DATABASE_ERROR` or a `CONFLICT`: the claim's lock timeout
(`55P03`) is mapped to the first where the kit claims, before any other handler sees it.

### Handle

One `GlobalExceptionHandler` (`@RestControllerAdvice`, with no package restriction, so routing
errors with no handler reach it too) in `core/adapter/in/web/`. The exception types it maps are
each stack's own (`### Reactive`, `### Servlet` below). It logs WARN for 4xx and ERROR for 5xx with status, code and
path, never the message and never the stack trace (the cause was logged where it was caught).
The one exception is the last-resort `Exception` handler: an exception that reaches it was
caught and logged nowhere, so it logs ERROR with the exception there; the fix is to catch it
where it starts. An error raised in a filter, outside every handler, reaches the kit's
`LastResortErrorHandler` instead, with the same envelope and the same log rules.

### The envelope

Every response body is an `ApiResponse` from `core/response/`:

```java
@Data @Builder @NoArgsConstructor @AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ApiResponse<T> {
    private boolean success;
    private int status;
    private String message;
    private T data;
    private ProblemDetail error;
    private ApiMeta meta;

    public static <T> ApiResponse<T> ok(T data, String message) { … }
    public static <T> ApiResponse<T> ok(T data, String message, PaginationMeta pagination) { … }
    public static <T> ApiResponse<T> created(T data, String message) { … }
    public static <T> ApiResponse<T> error(ProblemDetail problem) { … }
}
```

- `ApiMeta`: `timestamp`, `requestId` (the request's `Trace-Id`: the W3C trace id, the same value as
  the `Trace-Id` response header, accepted: P42), `version`, and `pagination` for lists.
- `PaginationMeta`: `offset`, `limit`, `totalElements`, `totalPages`; `PaginationMeta.single(n)`
  for an unpaged list.
- `ProblemDetail` (RFC 9457, which replaced RFC 7807 with the same members): `type` (problem
  base URI + slug), `title`, `status`, `detail`, `instance` (the path), and two extension
  members, `code` (the `ErrorCode` name, or `HTTP_<status>` for Spring's own errors) and
  `timestamp` (an `Instant`, `…Z`).

The problem stays **inside** the envelope, with `Content-Type: application/json` (decided: D1).
Clients parse one shape and branch on `success` or the HTTP status. Spring's own errors (no
route 404, wrong method 405, unsupported media type 415, unreadable input 400) keep their status
and come back in the same envelope: `GlobalExceptionHandler` answers them, and
`spring.webflux.problemdetails.enabled=false` (reactive) or `spring.mvc.problemdetails.enabled=false`
(servlet) keeps Spring's plain problem+json bodies off.
Neither `detail` nor any other member ever echoes a value the client sent.

Kit: `ErrorResponseIntegrationTest` (404 and 405 in the envelope, nothing echoed; the servlet one
also 415, malformed JSON, an invalid field, an `AppException` and errors raised in a filter) and
`GlobalExceptionHandlerTest`.

```json
{
  "success": true,
  "status": 201,
  "message": "Vital sign recorded successfully",
  "data": { "id": "3f9c1e0a-…", "patientId": "8d2c4f1e-…", "type": "PULSE", "value": 72, "unit": "bpm",
            "createdAt": "2026-11-18T10:42:07.151Z" },
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "4bf92f3577b34da6a3ce929d0e0e4736", "version": "v1" }
}
```

```json
{
  "success": false,
  "status": 404,
  "error": {
    "type": "https://api.eliooo.org/errors/not-found",
    "title": "Not Found",
    "status": 404,
    "detail": "Patient not found",
    "instance": "/api/v2/health-record/patient/vitals",
    "code": "PATIENT_NOT_FOUND",
    "timestamp": "2026-11-18T10:42:07.156Z"
  },
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "4bf92f3577b34da6a3ce929d0e0e4736", "version": "v1" }
}
```

### Reactive

#### Handler types

`GlobalExceptionHandler` maps `AppException`, `WebExchangeBindException` (Bean
Validation), `ConstraintViolationException`, `HandlerMethodValidationException` (a constrained
handler parameter, named as the client sent it), `ServerWebInputException`,
`DataAccessResourceFailureException`, `CannotCreateTransactionException` and `R2dbcTimeoutException`
(no connection, or no transaction start: 500 `DATABASE_ERROR`, logged once with the exception),
Spring's own `ResponseStatusException` (no route 404, wrong method 405: the status is kept, never turned into
a 500, and so are Spring's own headers for it, `Allow` on a 405 and `Accept` on a 415, as on the
servlet stack), and a last-resort `Exception` → `INTERNAL_ERROR`.

```java
@ExceptionHandler(AppException.class)
public Mono<ResponseEntity<ApiResponse<Void>>> handleAppException(AppException ex, ServerHttpRequest request) {
    return respond(ex.getErrorCode(), ex.getDetails(), request);
}

/** Every answer for an ErrorCode: one log line by status, the problem, and Retry-After when the code has one. */
private Mono<ResponseEntity<ApiResponse<Void>>> respond(ErrorCode errorCode, String detail,
                                                       ServerHttpRequest request) {
    String path = request.getPath().value();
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

/** The envelope is JSON whatever the request's Accept says, as on the servlet stack. */
private static Mono<ResponseEntity<ApiResponse<Void>>> json(ResponseEntity.BodyBuilder response, ProblemDetail problem) {
    return Mono.just(response.contentType(MediaType.APPLICATION_JSON).body(ApiResponse.error(problem)));
}
```

Every answer sets `Content-Type: application/json` itself (`json(…)`: `contentType(MediaType.APPLICATION_JSON)`),
as on the servlet stack, so it is JSON whatever the request's `Accept` says. Left to content negotiation, a client
asking for HTML would get 406 instead of the real status, without its `Retry-After` or `Allow`.
`ErrorResponseIntegrationTest` pins 404, 405 and 503 asked for as HTML. A status error raised in a filter keeps
its status even when `HttpStatus` does not name it (499 is `HTTP_499`).

A functional repo uses the same `GlobalExceptionHandler`, as long as its handlers signal errors in the `Mono` (§6). An error raised in a filter, outside every handler, reaches the kit's `LastResortErrorHandler` (a `WebExceptionHandler` ahead of Boot's): the envelope, and a log line with the path only, never the query.
Kit: `kit/reactive/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`.

#### Compensation: Mono.usingWhen, not onErrorResume

When a step has an outside side effect (an account created at the identity provider, an
uploaded file) and a later step fails, undo it with `Mono.usingWhen(resource, use,
onComplete, onError, onCancel)`. `onErrorResume` does not run on cancellation, so a client
that disconnects mid-request leaves an orphan.

```java
return Mono.usingWhen(
        identityPort.createAccount(request),                       // the side effect
        account -> persistencePort.create(toDomain(request, account)),
        account -> Mono.empty(),                                   // success: keep it
        (account, e) -> identityPort.deleteAccount(account.id()),  // failure: undo
        account -> identityPort.deleteAccount(account.id()));      // cancelled: undo
```

### Servlet

#### Handler types

`GlobalExceptionHandler` returns `ResponseEntity<ApiResponse<Void>>` and takes the
`HttpServletRequest`; the path it logs and puts in `instance` is `request.getRequestURI()`, never
the query. It maps:

| Exception | Answer |
|---|---|
| `AppException` | its code's status and name |
| `MethodArgumentNotValidException` (a `@Valid` body), `ConstraintViolationException`, `HandlerMethodValidationException` (a constrained handler parameter) | 400 `FIELD_INVALID`, `Invalid fields: <names>`, never the values |
| `HttpMessageNotReadableException` (malformed JSON), `MethodArgumentTypeMismatchException`, `ServletRequestBindingException` (missing header or parameter), `MissingServletRequestPartException` | 400 `REQUEST_INVALID`; a 5xx binding error (a path variable missing from its route) keeps its status, `HTTP_500`, as on the reactive stack |
| `DataAccessResourceFailureException` (`CannotGetJdbcConnectionException` included), `CannotCreateTransactionException` | 500 `DATABASE_ERROR`, no detail beyond the code's text, logged once here with the exception |
| `NoResourceFoundException` (no route), `HttpRequestMethodNotSupportedException`, `HttpMediaTypeNotSupportedException`, `ErrorResponseException` (`ResponseStatusException` included) | their own status, code `HTTP_<status>`, their headers (`Allow`, `Accept`) |
| any other `Exception` | a Spring `ErrorResponse` with a 4xx status keeps it, as above; everything else is 500 `INTERNAL_ERROR`, logged here with its stack trace |

```java
@ExceptionHandler(AppException.class)
public ResponseEntity<ApiResponse<Void>> handleAppException(AppException ex, HttpServletRequest request) {
    return respond(ex.getErrorCode(), ex.getDetails(), request);
}
```

Every answer sets `Content-Type: application/json` itself, so it is JSON whatever the request's
`Accept` says. Left to content negotiation, a client asking for HTML would get no body Spring can
write, and Spring would forward the error to `/error`, which the security chain denies (§6): 401
or 403 instead of the real status. `ErrorResponseIntegrationTest` pins 404 and 405 asked for as HTML.
`spring.mvc.problemdetails.enabled=false` (the kit's `application.properties`) keeps Spring's own
problem+json bodies off.
Kit: `kit/servlet/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`.

#### Errors raised in filters

An exception thrown in a servlet filter never reaches a `@RestControllerAdvice`. Left alone, it
reaches the servlet container, which logs it a second time and forwards to Boot's error page, with
Boot's own body. The kit's `LastResortErrorHandler` is a `OncePerRequestFilter` ordered right after
`IWebFilter` (`Ordered.HIGHEST_PRECEDENCE + 3`), around every other filter, security included. It
catches what the chain throws and, unless the response is already committed, answers in the
envelope: an `AppException` with its code, a Spring `ErrorResponse` (`ResponseStatusException`)
with its status as `HTTP_<status>`, anything else as 500 `INTERNAL_ERROR`, logged there with its
stack trace. Its log line carries the request's MDC, and `IWebFilter`'s response line shows the
status it wrote.
Kit: `kit/servlet/src/main/java/{{rootPath}}/core/adapter/in/web/LastResortErrorHandler.java`.

#### Compensation: try/finally or a compensating call

When a step has an outside side effect (an account created at the identity provider, an uploaded
file) and a later step fails, undo it with an explicit compensating call, then let the failure
go on. A blocking request has no cancellation signal to miss: a client that disconnects does not
stop the thread, so `catch` (or `finally` on a success flag) runs. Never swallow the failure:
the compensation runs, the original exception still reaches the handler.

```java
Account account = identityPort.createAccount(request);              // the side effect
try {
    return persistencePort.create(toDomain(request, account));
} catch (RuntimeException e) {
    try {
        identityPort.deleteAccount(account.id());                   // failure: undo
    } catch (RuntimeException undo) {
        e.addSuppressed(undo);                                      // a failed undo rides along
    }
    throw e;                                                        // and never swallow it
}
```

If the compensating call fails too, its adapter logs that failure where it is caught, and it is
added to the original exception as a suppressed one: the original is still the one rethrown, and
its stack trace shows both.

### Rules

- **Convention** Business errors are thrown as `AppException(ErrorCode[, detail[, cause]])` only.
- **Enforced** One `ErrorCode` catalogue in `core.validation`, each code with its HTTP status (ArchitectureTest).
- **Convention** Error codes are UPPER_SNAKE_CASE with a domain prefix; messages hold no personal data.
- **Convention** One `GlobalExceptionHandler` per root package; never a second `@RestControllerAdvice`.
- **Convention** The handler logs WARN (4xx) or ERROR (5xx) with status, code and path; no message, no stack trace; only the last-resort handler logs the stack of an exception nothing caught. (accepted: P9)
- **Convention** Exception details carry ids, never personal data; a handler test asserts it. (accepted: P2)
- **Enforced** One `ApiResponse` envelope in `core.response` (ArchitectureTest); errors are an RFC 9457 `ProblemDetail` inside it, with `Content-Type: application/json`. (decided: D1)
- **Enforced (kit)** Spring's own errors keep their status and arrive in the envelope with code `HTTP_<status>`; no error body echoes a submitted value (`ErrorResponseIntegrationTest`). (decided: D1)
- **Enforced (kit)** A constrained handler parameter (`@RequestParam @Min(1) int count`) answers 400 `FIELD_INVALID` naming the parameter as the client sent it, never its value (`ErrorResponseIntegrationTest`). (accepted: P37)
- **Enforced (kit)** The same key with another request is 422 `IDEMPOTENCY_KEY_REUSED`; a key whose first request still runs after 5 s is 409 `IDEMPOTENCY_IN_PROGRESS` (`IdempotencyIntegrationTest`). (accepted: P44)
- **Enforced (kit)** A failure to get a database connection or to start a transaction answers 500 `DATABASE_ERROR`, logged once at ERROR with the exception, whichever layer met it first (`GlobalExceptionHandlerTest`, `DatabaseUnavailableIntegrationTest`). (accepted: P38)
- **Convention** [reactive] Compensation for outside side effects uses `Mono.usingWhen`, never `onErrorResume`.
- **Convention** [servlet] Compensation for an outside side effect is an explicit compensating call in `catch` (the exception rethrown) or `finally`; the failure is never swallowed.
- **Enforced (kit)** [servlet] An error raised in a filter answers in the envelope through `LastResortErrorHandler`, a filter around every other filter, never Boot's error page; a stack trace never reaches a body (`ErrorResponseIntegrationTest`). (decided: D1)
