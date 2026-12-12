## 7. Logging

Log a lot, at the right level. Every layer logs every outcome; only the place where a thing
is decided or fails logs above DEBUG. Production at INFO shows one line per event; DEBUG
shows its whole path.

### Levels

| Level | Use for | Example |
|---|---|---|
| INFO | State changes and outcomes an operator would ask about | `Vital sign recorded: id={}, patientId={}` |
| WARN | A rejected or unresolvable request that is not a system fault, logged where the rejection is decided | `Patient not found for the caller: userId={}` |
| ERROR | An unexpected failure, logged where the cause is caught, the exception passed last so the stack trace is kept | `log.error("Vital sign insert failed: patientId={}", id, e)` |
| DEBUG | Anything per request or per row: entries, reads, cache hits, lines that pass an outcome along | `Recording vital sign` |

### Layer × outcome

| Layer | Entry | Success | Rejection | Failure |
|---|---|---|---|---|
| Controller / handler | DEBUG | DEBUG | DEBUG, passing | DEBUG, passing |
| Service | DEBUG | INFO, the outcome | WARN, where it decides | DEBUG, passing |
| Persistence / client adapter | DEBUG | DEBUG | — | ERROR + exception, where it is caught |
| `GlobalExceptionHandler` | — | — | WARN: status, code, path | ERROR: status, code, path, no stack trace |
| `IWebFilter` | INFO: one request line | INFO: one response line | INFO: response line | INFO: response line |

- Every reactive chain keeps `doOnSuccess`/`doOnComplete` and `doOnError`.
- **A passing line logs `ErrorCodes.of(e)`**: the `ErrorCode` name for an `AppException`,
  the exception's class name otherwise. It never logs `e.getMessage()`: a message can carry
  personal data.
- **An error is logged once**, with its exception, where the cause was caught. Every other
  layer passes it along at DEBUG. The handler logs status, code and path only. An error
  thrown outside any adapter gets its own ERROR line at the throw site.
- No logging inside validators or repository interfaces.

```java
public Mono<VitalSignResponseDto> recordOwn(Caller caller, RecordVitalSignRequestDto request, IdempotencyKey key) {
    log.debug("Recording vital sign");

    // The key's claim (first) and complete (last) are left out here: §9, Idempotency.
    return resolvePatient(caller)
            .flatMap(patient -> {
                VitalSign reading;
                try {
                    reading = VitalSign.create(patient.id(), request.type(), request.value());   // the rule, §5
                } catch (AppException e) {
                    log.warn("Vital sign rejected: patientId={}, code={}",
                            patient.id(), e.getErrorCode());
                    return Mono.<VitalSign>error(e);
                }
                return vitalSignPersistencePort.create(reading);
            })
            .map(responseMapper::toDto)
            .doOnSuccess(saved -> log.info("Vital sign recorded: id={}, patientId={}",
                    saved.id(), saved.patientId()))
            .doOnError(e -> log.debug("Recording vital sign failed: error={}", ErrorCodes.of(e)));
}

/** caller -> patient. A miss is a rejected request (WARN), not a system fault. */
private Mono<PatientRefDto> resolvePatient(Caller caller) {
    return patientUseCase.findByIdentity(caller.userId())
            .switchIfEmpty(Mono.defer(() -> {
                log.warn("Patient not found for the caller: userId={}", caller.userId());
                return Mono.error(new AppException(ErrorCode.PATIENT_NOT_FOUND));
            }));
}
```

```java
// core/util/exception/ErrorCodes.java
public final class ErrorCodes {

    private ErrorCodes() {
    }

    public static String of(Throwable e) {
        if (e instanceof AppException appException) {
            return appException.getErrorCode().name();
        }
        return e == null ? "null" : e.getClass().getSimpleName();
    }
}
```

### What one request prints

`POST /api/v2/health-record/patient/vitals`, four outcomes. Lines marked `·` appear only at
DEBUG; at INFO each request is two to four lines.

```
201 recorded
  INFO  IWebFilter                   Request received: POST /api/v2/health-record/patient/vitals headers=[authorization, content-type, traceparent] contentType=application/json
· DEBUG VitalSignController          POST /patient/vitals
· DEBUG VitalSignService             Recording vital sign
· DEBUG VitalSignPersistenceAdapter  Vital sign persisted: id=3f9c…
  INFO  VitalSignService             Vital sign recorded: id=3f9c…, patientId=8d2c…
· DEBUG VitalSignController          POST /patient/vitals done: status=201 CREATED
  INFO  IWebFilter                   Response sent: 201 CREATED in 44 ms

404 unknown patient
  WARN  VitalSignService             Patient not found for the caller: userId=7c1e…   (decided here)
· DEBUG VitalSignService             Recording vital sign failed: error=PATIENT_NOT_FOUND
· DEBUG VitalSignController          POST /patient/vitals failed: error=PATIENT_NOT_FOUND
  WARN  GlobalExceptionHandler       Application error at /api/v2/health-record/patient/vitals: 404 PATIENT_NOT_FOUND

400 value not allowed
  WARN  VitalSignService             Vital sign rejected: patientId=8d2c…, code=VITAL_SIGN_VALUE_INVALID
· DEBUG …                            (passing lines, error=VITAL_SIGN_VALUE_INVALID)
  WARN  GlobalExceptionHandler       Application error at …: 400 VITAL_SIGN_VALUE_INVALID

500 database down
  ERROR VitalSignPersistenceAdapter  Vital sign insert failed: patientId=8d2c…
        io.r2dbc.postgresql…PostgresConnectionException: Connection refused  (the only stack trace, message kept, §7 below)
· DEBUG …                            (passing lines, error=DATABASE_ERROR)
  ERROR GlobalExceptionHandler       Application error at …: 500 DATABASE_ERROR      (no stack trace)
```

### Never in a log line

- Clinical values and free text (PHI): `value=120 secondaryValue=80`, `note="chest pain"`. Any field
  of a health record other than its ids is a value, **enums included**: `type=BLOOD_PRESSURE`,
  `severity=SEVERE`, `category=DRUG` beside a patient id say what is wrong with that person
  (accepted: P32). Log the record's id; support finds the rest through it.
- Personal data in clear: a username, mobile number, email, name or national id. Log the
  database id instead; only where a value must appear, `piiMasker.mask(value)`.
- Tokens and credentials: `Authorization: Bearer …`, passwords, codes sent to users.
- Identity-header values and header maps (`request.getHeaders()`). Whose request it was is
  already on the line: `userId` (the token's subject, an opaque key) is in the MDC.
- Cached values.
- Whole objects: a domain object, entity or DTO passed to `{}`. Log its id instead
  (`patientId={}`); the field name says which id you mean.
- `e.getMessage()` copied into the line's text. Pass the exception itself as the last argument:
  its stack trace prints in full, message included, so the developer sees the whole error
  (D17 amended 2026-11-24). Where the code knows a message carries values, log what identifies
  the failure instead: a constraint violation is logged by constraint name and ids (P17).

Prompt and response bodies, OCR text and similar payloads are DEBUG at most, and only when
they hold no personal data.

### PiiMasker

`core/util/PiiMasker` is the one masker for logs, a bean (decided: D17). It masks **fully** by
default: `piiMasker.mask("01700000001")` is `****`. A project whose applicable law and hospital or
partner agreements allow it sets `elioo.logging.pii.visible-chars` (for example 2: `01****01`);
a value no longer than twice that stays fully masked. Prefer the id: a database key tells support
everything and a reader nothing. No local mask helpers; a partly shown value in an API response is
a wire contract, kept in its own method and never routed through `PiiMasker`.
Kit: `kit/common/src/main/java/{{rootPath}}/core/util/PiiMasker.java`.

### The request filter

`core/filters/IWebFilter` does three things per request:

1. Takes `Trace-Id` from `traceparent`: it is the request's W3C trace id, the caller's when its
   `traceparent` is continued (the gateway's, or another service's), else a new trace's, and the
   same value as `traceId`. With no current span (tracing absent, as in slice tests) it is a new
   random 32-hex id (`TraceIds.w3cOrNew`). Returns it in the `Trace-Id` response header. A
   client's own id, `client-request-id` or, when that is absent, a bare `trace-id` (a client with
   no gateway in front), is kept only if it is letters, digits and dashes, 64 at most
   (`TraceIds.clientRequestId`), and is logged as `client-request-id`, never used as the trace id.
   Anything else (a newline that forges a log line) is dropped, not replaced. No `trace-id` header
   is added to the request or sent downstream; only W3C propagation is read and sent
   (`management.tracing.propagation.type=W3C`), so a B3 header from outside opens no trace
   (accepted: P42).
2. Puts `Trace-Id`, `client-request-id`, `Method` and `Uri` on every log line of the request
   (how depends on the stack: `### Reactive` and `### Servlet` below).
3. Logs **one** request line at INFO with method, path, header names and content type, and
   **one** response line with status and duration. Header names only, never values.

Its behaviour changes through properties, not by replacing the filter (§3):

```properties
elioo.web.request-log.enabled=true
elioo.web.request-log.skip-paths=/actuator,/swagger-ui,/v3/api-docs,/webjars
```

### Context on every line, on every thread

Each log line carries, without anyone writing it (decided: D17, D18):

| MDC key | Set by |
|---|---|
| `traceId`, `spanId` | Micrometer Tracing on the OpenTelemetry bridge; the W3C `traceparent` header is read and continued automatically |
| `Trace-Id` | `IWebFilter`: the same W3C trace id as `traceId`, also returned as the `Trace-Id` response header (accepted: P42) |
| `client-request-id` | `IWebFilter`: the client's own id (`client-request-id`, or a bare `trace-id`), when it is safe; absent otherwise (accepted: P42) |
| `Method`, `Uri` | `IWebFilter` |
| `userId` | Right after authentication: the token's subject, as it is, put in the MDC by `CallerContextFilter` and into W3C baggage (on the servlet stack by `CallerBaggageFilter`, right after the security chain), so it reaches the MDC (correlation field) and every outbound call (remote field) made after it; a call made inside the security chain (the strict-mode revocation check) carries no `userId` baggage. A gateway in front sends the same subject as baggage; the service drops an HTTP caller's `userId` baggage and logs its own token's. The issuer must use an opaque id as the subject; an email or phone number there would be personal data on every line |

`userId` baggage is logging only (accepted: P42). The token wins: after authentication
the token's subject is put into baggage, and that is the `userId` every line
logs and every outbound call made after authentication carries (`baggage: userId=<sub>`; Boot also
sends a remote field as a header of its own name). A call made inside the security chain (the
strict-mode revocation check) carries none: the servlet baggage opens right after the chain. A caller's baggage that names another `userId` is one WARN per request,
`Baggage userId differs from the token's subject; the token wins`, without either value: the
subject is already the line's `userId`. Baggage never authenticates and never authorizes: a request
with baggage and no token is 401 like any other. An HTTP caller's entry never enters the request's
trace context either, whether it came as `baggage` or as a plain `userId` header (Boot reads a
remote field under its own name too): `core/config/BaggageConfig` drops it as an inbound request's
headers are read (the stack's server request is the only carrier it touches), so it cannot reach a
line before authentication, return when an earlier span is current again, or be sent on, not even
from a public route, where no token replaces it. Every other carrier keeps it: a Kafka listener has
no token, so the producer's `userId` baggage is what its lines carry.
One caller keeps its baggage: a trusted internal service's own token, a client-credentials JWT whose
roles (read from `elioo.security.roles-claim`, so the realm role under Keycloak) hold
`elioo.security.service-role` (default `internal-service`, env `SERVICE_ROLE`). That service acts for
a user, so the `userId` it was sent stays the line's `userId` and goes on downstream, with no WARN;
sent none, its own subject is the `userId`. A user token still wins, and the role is read from the
verified token only, never from a header; the filter re-reads the caller's `baggage` header itself,
because `BaggageConfig` has already dropped it from the trace context. Never authorization.
The baggage properties are `management.tracing.baggage.remote-fields=userId` and
`management.tracing.baggage.correlation.fields=userId`, never `tag-fields`: `userId` is no span
attribute. On the reactive stack the subject is written with `ReactorBaggage.append`, which needs
Micrometer's baggage accessor (`core/logging/BaggagePropagationConfig`); on the servlet stack it is
a baggage scope that `CallerBaggageFilter`, a servlet filter right after Spring Security's chain,
opens around the rest of the request. Not inside the chain: Spring Security observes its chain with
a span whose scope closes when the request leaves the chain, so a scope opened inside it would close
out of order and leave that span, and the caller's `userId`, on a pooled thread for its next
request (`LogContextIntegrationTest` proves a request leaves nothing on its thread).
`PropagationIntegrationTest` proves both against a stand-in downstream, with forged `baggage` and
a plain `userId` header, with a token and on a public route without one.

### At the gateway

The gateway (`platform/gateway/`, accepted: P49) is where a trace starts and where the request is first seen. It is the trust boundary:

- `traceparent`, `tracestate` and `baggage` from outside are never extracted, and are stripped from the request. Every request starts a new, sampled trace (`sampling.probability=1.0`), so a caller cannot choose the trace or force a sampling decision.
- `userId` baggage is set only there, after an active token check: `baggage: userId=<sub>` goes downstream. Services take it as §7 describes; nobody else sets it.
- `Trace-Id`, on every response, is the W3C trace id, and so is `meta.requestId` in a refusal. A client's own `trace-id` travels downstream as `client-request-id`, checked as above.
- One access line per request, JSON on stdout: method, route id, masked path, status, duration, `userId`, `traceId`, `client-request-id` and client IP. A client that left before any status was sent is logged with status 0.
- One activity record per request, refused ones included, after the response completes, sent to the topic `gateway.activity.v1`: `time`, `userId` (null when none), `method`, `route`, `status`, `durationMs`, `traceId`, `clientIp`, `appVersion`, `platform`, `gatewayInstance`. `route` is the path with every UUID or all-digit segment as `{id}`, capped at 512 characters, never with a query. No bodies, no query strings, no headers.
- Activity is lossy on purpose. A bounded queue of 10 000 and one sender thread hold the records; a full queue or a failed send drops the record and counts it (`activity.dropped`). No Kafka call runs on a request thread, so a slow broker never slows a request.
- With tenancy on (§18, accepted: P51), the access line and the MDC carry `tenantId` once the tenant is resolved, and never a stale one. The activity record carries `tenantId` (absent without a tenant, so a record with none is still valid on `gateway.activity.v1`), the Kafka header `tenant-id` and the key `<tenant>:<user or IP>`. The gateway puts no `tenantId` in baggage: a service takes the tenant from the token.
- The client IP appears only in the access line and in activity records. It is never a metric tag or a span attribute (P32, P33).

### Reactive

`IWebFilter` is a `WebFilter`, first in the chain. It reads the trace id from the request's
observation (WebFlux starts it before any filter), writes `Trace-Id`, `client-request-id`,
`Method` and `Uri` into the Reactor context, and `CallerContextFilter` writes `userId` there.

`spring.reactor.context-propagation=auto` makes Reactor restore these around every signal on
whichever thread runs it, and put the previous values back afterwards, so nothing leaks to the
next request on that thread. `core/logging/ContextPropagationConfig` registers one Micrometer
`ThreadLocalAccessor` per key. This replaces `HooksConfig` and its hand-copied MDC map, which set
the MDC once per operator subscription and never cleared it: a line could carry another
request's trace id. Proved by `LogContextIntegrationTest`, which reads the JSON lines on stdout: a line
logged on another thread has `userId` and both trace ids; 20 concurrent callers never see each
other's; work on a worker after a request finds no `userId`.

### Servlet

`IWebFilter` is a `OncePerRequestFilter` ordered right after Micrometer's
`ServerHttpObservationFilter` (`Ordered.HIGHEST_PRECEDENCE + 2`, one after it), so its own two
lines carry `traceId` and `spanId` too. No context propagation is needed: the MDC is thread-local
and each request runs on its own virtual thread. The rule is the one every thread-local needs:
put at the start, remove in `finally`, exactly the keys you put.

```java
MDC.put(MDCKeys.REQUEST_TRACE_ID, traceId);
clientRequestId.ifPresent(id -> MDC.put(MDCKeys.CLIENT_REQUEST_ID, id));
MDC.put(MDCKeys.METHOD, request.getMethod());
MDC.put(MDCKeys.URI, path);
try {
    if (logged) {
        logRequest(traced, path);
    }
    chain.doFilter(traced, response);
} finally {
    if (logged) {
        logResponse(response, startedAtNanos);
    }
    MDC.remove(MDCKeys.REQUEST_TRACE_ID);
    MDC.remove(MDCKeys.CLIENT_REQUEST_ID);
    MDC.remove(MDCKeys.METHOD);
    MDC.remove(MDCKeys.URI);
}
```

`CallerContextFilter`, also a `OncePerRequestFilter`, sits in the security chain right after
authentication and does the same for `userId` (and `tenantId`). It is not a bean: as one, the servlet container
would run it a second time, outside the chain. The request line is logged before authentication
and carries no `userId`; every line after authentication does, a refusal's included (the revocation
check's, a malformed `X-Subject-Ref`'s: §6).

The MDC does not follow work to another thread. A task a request hands to an executor or to
`CompletableFuture.supplyAsync` logs with an empty context, or with a pooled thread's stale one.
Keep a request's work on its own thread (blocking is the model, §5), or copy the MDC into the task
(`MDC.getCopyOfContextMap()`, then `MDC.setContextMap(…)`) and clear it in `finally`.

`IWebFilterTest` and `CallerContextFilterTest` prove each filter removes exactly its keys, also
when the chain throws; on virtual threads a missing removal would not show in the logs.
`LogContextIntegrationTest` reads the JSON lines on stdout: every line of a request carries
its `traceId` and `Trace-Id`, the `Trace-Id` response header is the logged one, the handler's line
carries `userId`, 20 concurrent callers never see each other's, and the next request, made without
a token, logs no `userId`.
Kit: `kit/servlet/src/main/java/{{rootPath}}/core/filters/IWebFilter.java` and
`kit/servlet/src/main/java/{{rootPath}}/core/security/CallerContextFilter.java` (with
`CallerBaggageFilter.java` beside it).

### logback-spring.xml

Logs go to stdout, one JSON object per line, and to no file (accepted: P43, which amends D13). The
platform collects a container's stdout. A file inside a container needs a volume to survive a
restart and a cap to keep it from filling the disk, and only adds a second copy to collect.
There is no `LOG_DIR`, no file appender and no log volume, so P18's cap has nothing left to cap.

- `Json`, on the root logger under every profile set but `local`: a `ConsoleAppender` with
  `LogstashEncoder`. A newline or a quote in a message is escaped inside the JSON string, so one
  event is always one line and a message cannot forge another.
- `Text`, on the root logger under the `local` profile only: the coloured pattern with app name,
  `spanId`, `traceId`, `Method`, `Uri`, `client-request-id` and `userId`, for a developer running the jar
  in a terminal. The compose image runs without `local` and logs JSON, as production does.

Each appender is declared inside the `<springProfile>` that uses it (`Text` under `local`, `Json`
under `!local`): an appender declared but not referenced makes Logback print a status block at
startup. The banner is off (`spring.main.banner-mode=off`; `console` again in
`application-local.properties`), because Spring prints it on stdout before logging starts. So stdout
carries JSON objects and nothing else, which `build-sample.sh --up` checks line by line (§12).

Every JSON line carries:

| Field | From |
|---|---|
| `@timestamp`, `level`, `logger_name`, `thread_name`, `message`, `stack_trace` | the encoder |
| `traceId`, `spanId`, `Trace-Id`, `client-request-id`, `userId`, `Method`, `Uri` | the MDC (the table above); a key absent from the MDC is absent from the line |
| `service.name` | `spring.application.name` |
| `service.version` | `SERVICE_VERSION`, default `unknown` |
| `deployment.environment` | `DEPLOYMENT_ENVIRONMENT`, default `unknown` |

The three resource fields are the OpenTelemetry resource every span and metric carries, read
from the same `management.opentelemetry.resource-attributes.*` properties, so a log line, its
trace and its metrics are found by the same service, version and environment.

Stack traces keep their exception messages, in both appenders (`%ex` in the pattern, the
encoder's default `stack_trace` in JSON). Tanvir amended D17 on 2026-11-24: "Developers must see
everything except PII. No exception can be cut. If that means an error prints PII, then be it, but I can't
lose important error info." So the code's own lines log ids, never values, and a known
value-carrying failure (a constraint violation) is logged by what identifies it (P17); a
message from a driver or library is printed as it is.

Tests read the logs from stdout: a test class takes `@ExtendWith(OutputCaptureExtension.class)`,
its methods a `CapturedOutput`, and `LogLines` (in the kit's integration tests) turns the captured
output into the JSON lines, skipping anything else that is not a JSON object (the test's own
output, Gradle's).

Levels per package switch by environment without a deploy:

```properties
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Kit: `kit/common/src/main/resources/logback-spring.xml`.

### Telemetry

Traces and metrics leave the service over OTLP; logs stay on stdout (accepted: P43). Every service
applies the same contract:

- **Endpoint:** OTLP over HTTP to `OTEL_EXPORTER_OTLP_ENDPOINT`, default `http://localhost:4318`:
  traces to `<endpoint>/v1/traces`, metrics to `<endpoint>/v1/metrics`. OTLP log export is off.
- **Export never touches a request:** spans go through Boot's batching processor (queue 2048, batch
  512, every 5 s; dropped when the queue is full) and the OTLP meter registry pushes on its own
  thread every step (1 min). A slow or absent Collector never slows or fails a request.
- **Resource:** `service.name` (= `spring.application.name`), `service.version` (`SERVICE_VERSION`)
  and `deployment.environment` (`DEPLOYMENT_ENVIRONMENT`), default `unknown`, on every span, metric
  and JSON log line, so all three signals are found by the same service, version and environment.
- **Metrics:** Micrometer's standard names (`http.server.requests`, `http.client.requests`, …), with
  latency histograms on for both, so the backend computes percentiles across replicas.
- **Propagation:** W3C only. Sampling is parent-based: a service follows its caller's decision, and
  a root trace (no gateway in front) is kept at `TRACING_SAMPLING`, default `1.0`.
- **Data:** no personal or health data in a span attribute or a metric tag (P32, P33); `userId` is
  baggage and an MDC key, never a span tag.

The service sends to a Collector and knows nothing past it. The Collector receives OTLP, protects
itself (`memory_limiter`), batches, and forwards to whichever backend the environment uses; the
backend, its retention and any sampling beyond the parent's decision are the Collector's concern,
not the service's. Swapping the backend changes the Collector's configuration, never the service.

Locally, compose's `telemetry` profile runs a Collector and a development backend (Grafana with
Tempo and Prometheus) beside the service (§12).

### Rules

- **Convention** Levels: INFO for outcomes, WARN where a request is rejected, ERROR where a failure is caught (exception last), DEBUG for everything else.
- **Convention** Every layer logs entry, success and failure as the layer × outcome table says.
- **Convention** [reactive] Every reactive chain keeps `doOnSuccess`/`doOnError`.
- **Convention** A line that passes an error along is DEBUG and logs `ErrorCodes.of(e)`; no code logs `e.getMessage()`.
- **Enforced (kit)** Stack traces keep their class and message in the JSON on stdout, so no error detail is lost (`LogContextIntegrationTest` reads stdout). (D17 amended 2026-11-24, accepted: P43)
- **Convention** An error is logged once, with its exception, where the cause is caught; the handler logs status, code and path without a stack trace. (accepted: P9)
- **Convention** Never log PHI, personal data in clear, tokens, identity-header values, header maps, cached values or whole objects; log ids. (accepted: P11)
- **Convention** No field of a health record is logged except its ids, enums included (`type`, `severity`, `category`); lines carry ids and error codes. (accepted: P32)
- **Convention** `PiiMasker` is the only masker for logs, fully masking by default; response masking is separate. (decided: D17)
- **Convention** The issuer's subject (`sub`, the `userId` on every line and in `created_by`) is an opaque id, never an email, phone number or username; the subject is logged as it is, not hashed. (accepted: P30)
- **Convention** The request filter logs one request line and one response line with header names only, never values. (accepted: P1)
- **Enforced (kit)** [reactive] `traceId`, `Trace-Id` and `userId` reach every line on every thread through Boot's context propagation, and do not leak to the next request (`LogContextIntegrationTest`). (decided: D18)
- **Enforced (kit)** [servlet] `IWebFilter` and `CallerContextFilter` put their MDC keys when the request starts and remove exactly those keys in `finally`; `traceId`, `Trace-Id` and `userId` reach every line of the request and do not leak to the next one, and no span or baggage is left on the request's thread (`IWebFilterTest`, `CallerContextFilterTest`, `LogContextIntegrationTest`). (decided: D18)
- **Convention** [servlet] Work a request hands to another thread (an executor, `CompletableFuture`) does not carry the MDC: keep it on the request's own virtual thread, or copy the MDC into the task and clear it in `finally`.
- **Enforced (kit)** A client's id (`client-request-id`, or `trace-id` without a gateway) is logged only if it is letters, digits and dashes, 64 at most, and is never the trace id. (accepted: P42)
- **Enforced (kit)** Trace-Id (log field and response header) is the W3C trace id continued from traceparent; no trace-id header is sent downstream (LogContextIntegrationTest, PropagationIntegrationTest). (accepted: P42)
- **Enforced (kit)** userId travels as W3C baggage on every outbound call made after authentication (not on a call made inside the security chain, such as the strict-mode revocation check); the token's subject wins over incoming baggage, with one WARN on a mismatch; baggage never authenticates; a trusted service token (`internal-service`) keeps the `userId` it was sent, with no WARN (PropagationIntegrationTest). (accepted: P42)
- **Enforced (kit)** Logs go to stdout, one JSON object per line, with the MDC keys and `service.name`, `service.version` and `deployment.environment`; a message with a newline stays one line (`LogContextIntegrationTest`). (accepted: P43)
- **Convention** No log files: no `LOG_DIR`, no file appender, no log volume; the coloured text form only under the `local` profile; package levels come from the environment. (accepted: P43)
- **Convention** No logging in validators or repository interfaces.
- **Convention** A masking annotation on fields (`@Sensitive`) is not used; whole objects are never logged instead. (rejected: P8)
- **Convention** The gateway logs and records ids and masked paths only: no header values, query strings or bodies; the client IP never in a metric tag or span attribute. (accepted: P49)
