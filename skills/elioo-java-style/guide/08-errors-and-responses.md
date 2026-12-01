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
with its HTTP status and a default message free of personal data.

```java
@Getter
public enum ErrorCode {

    FIELD_REQUIRED(400, "Field is required"),
    FIELD_INVALID(400, "Field has invalid value"),
    PATIENT_NOT_FOUND(404, "Patient not found"),
    VITAL_VALUE_SHAPE_INVALID(400, "Blood pressure needs two values; other readings need one"),
    AUTH_FORBIDDEN(403, "Access denied"),
    DOWNSTREAM_UNAVAILABLE(503, "A dependent service is unavailable"),
    DATABASE_ERROR(500, "Database operation failed"),
    INTERNAL_ERROR(500, "Unexpected error");

    private final int httpStatus;
    private final String message;

    ErrorCode(int httpStatus, String message) { … }
}
```

In a multi-module repo `ErrorCode` is an interface in `core-commons` and each service has its
own enum (§3).

### Handle

One `GlobalExceptionHandler` (`@RestControllerAdvice`, with no package restriction, so routing
errors with no handler reach it too) in `core/adapter/in/web/`. It maps `AppException`, `WebExchangeBindException` (Bean
Validation), `ConstraintViolationException`, `ServerWebInputException`, Spring's own
`ResponseStatusException` (no route 404, wrong method 405: the status is kept, never turned into
a 500), and a last-resort `Exception` → `INTERNAL_ERROR`. It logs WARN for 4xx and ERROR for 5xx with status, code and
path, never the message and never the stack trace (the cause was logged where it was caught).
The one exception is the last-resort `Exception` handler: an exception that reaches it was
caught and logged nowhere, so it logs ERROR with the exception there; the fix is to catch it
where it starts.

```java
@ExceptionHandler(AppException.class)
public Mono<ResponseEntity<ApiResponse<Void>>> handleAppException(AppException ex, ServerHttpRequest request) {
    ErrorCode errorCode = ex.getErrorCode();
    int httpStatus = errorCode.getHttpStatus();

    if (httpStatus >= 500) {
        log.error("Application error at {}: {} {}", request.getPath().value(), httpStatus, errorCode.name());
    } else {
        log.warn("Application error at {}: {} {}", request.getPath().value(), httpStatus, errorCode.name());
    }

    ProblemDetail problem = buildProblemDetail(errorCode, ex.getDetails(), request);
    return Mono.just(ResponseEntity.status(httpStatus).body(ApiResponse.error(problem)));
}
```

A functional repo uses the same `GlobalExceptionHandler`, as long as its handlers signal errors in the `Mono` (§6). An error raised in a filter, outside every handler, reaches the kit's `LastResortErrorHandler` (a `WebExceptionHandler` ahead of Boot's): the envelope, and a log line with the path only, never the query.
Kit: `kit/reactive/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java`.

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

- `ApiMeta`: `timestamp`, `requestId` (the trace id), `version`, and `pagination` for lists.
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
`spring.webflux.problemdetails.enabled=false` keeps Spring's plain problem+json bodies off.
Neither `detail` nor any other member ever echoes a value the client sent.

Kit: `ErrorResponseIntegrationTest` (404 and 405 in the envelope, nothing echoed) and
`GlobalExceptionHandlerTest`.

```json
{
  "success": true,
  "status": 201,
  "message": "Vital sign recorded successfully",
  "data": { "id": "3f9c1e0a-…", "patientId": "8d2c4f1e-…", "type": "BLOOD_PRESSURE", "unit": "mmHg",
            "measuredAt": "2026-11-18T08:30:00Z", "createdAt": "2026-11-18T10:42:07.151Z" },
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "9b2e41c07d3a", "version": "v1" }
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
  "meta": { "timestamp": "2026-11-18T10:42:07.156Z", "requestId": "9b2e41c07d3a", "version": "v1" }
}
```

### Compensation: Mono.usingWhen, not onErrorResume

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

### Rules

- **Convention** Business errors are thrown as `AppException(ErrorCode[, detail[, cause]])` only.
- **Enforced** One `ErrorCode` catalogue in `core.validation`, each code with its HTTP status (ArchitectureTest).
- **Convention** Error codes are UPPER_SNAKE_CASE with a domain prefix; messages hold no personal data.
- **Convention** One `GlobalExceptionHandler` per root package; never a second `@RestControllerAdvice`.
- **Convention** The handler logs WARN (4xx) or ERROR (5xx) with status, code and path; no message, no stack trace; only the last-resort handler logs the stack of an exception nothing caught. (accepted: P9)
- **Convention** Exception details carry ids, never personal data; a handler test asserts it. (accepted: P2)
- **Enforced** One `ApiResponse` envelope in `core.response` (ArchitectureTest); errors are an RFC 9457 `ProblemDetail` inside it, with `Content-Type: application/json`. (decided: D1)
- **Enforced (kit)** Spring's own errors keep their status and arrive in the envelope with code `HTTP_<status>`; no error body echoes a submitted value (`ErrorResponseIntegrationTest`). (decided: D1)
- **Convention** [reactive] Compensation for outside side effects uses `Mono.usingWhen`, never `onErrorResume`.
