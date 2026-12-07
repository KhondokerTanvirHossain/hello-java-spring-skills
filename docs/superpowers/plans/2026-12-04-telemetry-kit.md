# Telemetry kit (P42, P43) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every service built with the skill, on both stacks, emits telemetry the way P42 and P43
say:
- traces and metrics over OTLP to a Collector;
- JSON logs on stdout;
- one trace id everywhere, continued from `traceparent`;
- `userId` carried as W3C baggage, logging only.

The kit, the guide and both demos switch to this; `--up` proves it end to end against a local
Collector and a development backend.

**Architecture:**
- **Tracing and metrics:** Micrometer stays the API. `spring-boot-starter-opentelemetry` replaces
  `spring-boot-starter-zipkin`, so the bridge underneath is OpenTelemetry. Boot's batching span
  processor and the OTLP meter registry export asynchronously to `OTEL_EXPORTER_OTLP_ENDPOINT`.
- **Logs:** `logback-spring.xml` writes one JSON object per line to stdout; the log files go. The
  coloured text pattern remains for the `local` profile only.
- **`IWebFilter` (both stacks):** takes `Trace-Id` from the request's W3C trace. A client's own id
  (`client-request-id`, or a bare `trace-id` when no gateway is in front) is validated and logged,
  never used as the trace.
- **`CallerContextFilter` (both stacks):** puts the token's subject into `userId` baggage; the token
  wins over incoming baggage, with a WARN on a mismatch.
- **Local runs:** compose gains a `telemetry` profile with an OpenTelemetry Collector and
  `grafana/otel-lgtm`.

**Tech Stack:**
- Spring Boot 4.1.3: `spring-boot-starter-opentelemetry` and `spring-boot-starter-opentelemetry-test`,
  which bring Micrometer Tracing 1.7.3 with its OTel bridge, OpenTelemetry 1.62.0 and
  `micrometer-registry-otlp`.
- logstash-logback-encoder 9.0.
- `otel/opentelemetry-collector-contrib:0.165.0` and `grafana/otel-lgtm:0.41.0`.
- WireMock, Testcontainers, Java 25, Gradle 9.9.2.

**Spec:**
- `skills/elioo-java-style/decisions.md`: P42 "The gateway starts every trace; userId travels as
  baggage" and P43 "OpenTelemetry (OTLP) to a Collector instead of Zipkin", both accepted on
  2026-12-03. Read both in full.
- `docs/superpowers/specs/2026-12-03-gateway-design.md`, approved 2026-12-04: §5.9 (the services'
  side, which is this plan) and §5.7–§5.8 (the header contract: what the gateway sends a service).

The gateway itself is **not** in this plan; a later plan builds it. §N alone means
`skills/elioo-java-style/guide/NN-*.md`.

## Global Constraints

**Where this plan runs**
- It runs on the kit track's branch, **after** the "kit foundations" plan (security roles,
  idempotency, cache, page-size cap). That plan touches some of the same files
  (`application.properties`, `service.build.gradle`, `libs.versions.toml`, §2, `RULES.md`).
- Read every file fresh and edit by anchor, never by overwriting a whole file from memory.
- No push.
- Never open anything under `tests/behaviour/`.
- No employer, company, client or office product name in any file. `scripts/check-skill.sh names`
  fails on several, the auth server's product name among them, so §7 and §12 speak of "the auth
  server" and "the gateway".

**Signals: the P43 contract**
- **Endpoint:** OTLP over HTTP to `OTEL_EXPORTER_OTLP_ENDPOINT`, default `http://localhost:4318`:
  traces to `<endpoint>/v1/traces`, metrics to `<endpoint>/v1/metrics`. OTLP log export is off.
- **Export:** the span exporter is Boot's batching processor (asynchronous; queue 2048, batch 512,
  every 5 s; drops when full). The OTLP meter registry pushes on its own thread every step (1 min).
  Neither ever blocks or fails a request.
- **Resource:** `service.name` (= `spring.application.name`), `service.version`
  (`SERVICE_VERSION`, default `unknown`) and `deployment.environment` (`DEPLOYMENT_ENVIRONMENT`,
  default `unknown`) on every span, metric and JSON log line. Use the attribute name
  `deployment.environment` exactly as P43 writes it.
- **Metrics:** Micrometer's standard names. Latency histograms on for `http.server.requests` and
  `http.client.requests`.
- **Propagation:** W3C only (`management.tracing.propagation.type=W3C`). Sampling is
  parent-based: a service follows the parent's decision, and a root (no gateway) uses
  `TRACING_SAMPLING`, default `1.0`.
- **Data rules:** no personal or health data in span attributes or metric tags (P32, P33). `userId`
  is never a span tag (no `tag-fields`).

**Logs: the P43 contract**
- **Format:** stdout, one JSON object per line (`LogstashEncoder`), with:
  - the MDC keys `traceId`, `spanId`, `Trace-Id`, `client-request-id`, `userId`, `Method` and `Uri`;
  - the encoder's `@timestamp`, `level`, `logger_name`, `thread_name`, `message` and `stack_trace`;
  - the three resource fields named as above.
- **Stack traces:** keep their class and message (D17 amended 2026-11-24).
- **No log files:** no `LOG_DIR`, no `JsonFile` or `ErrorFile` appender, no log volume. D13 is
  amended by P43, and P18's cap has nothing left to cap.
- **Text format:** only when the `local` profile is active (`<springProfile name="local">`): the
  existing coloured pattern, with `client-request-id` in place of `Request-Trace-Id`. Every other
  profile set, compose's app included, gets JSON.

**Trace identity and caller (P42, gateway §5.7–§5.9)**
- **`Trace-Id`:** the MDC key and the response header are the current W3C trace id (32 lowercase
  hex), the same value as `traceId`. With no current span (tracing absent, as in slice tests), it
  is a new random 32-hex id.
- **Client id:** an incoming `client-request-id` or, when that is absent, an incoming `trace-id`
  is kept only if it matches `[A-Za-z0-9-]{1,64}`. It goes into the MDC as `client-request-id`,
  is never used as `Trace-Id`, and is dropped (not replaced) otherwise.
- **No `trace-id` header** is added to the request or sent on any outbound call.
- **`userId` baggage:** `userId` is a baggage remote field and correlation field
  (`management.tracing.baggage.remote-fields=userId`,
  `management.tracing.baggage.correlation.fields=userId`).
  - After authentication the token's subject is put into baggage, so every outbound call carries
    `baggage: userId=<sub>`.
  - When incoming baggage `userId` differs from the subject, there is one WARN per request,
    exactly: `Baggage userId differs from the token's subject; the token wins`. The WARN never
    logs either value; the subject is already the line's `userId`.
  - The token's value is the one logged and propagated.
  - Baggage never authenticates and never authorizes.

**Local stack (`--up`)**
- **Collector:** `otel/opentelemetry-collector-contrib:0.165.0`, configured by
  `config/otel/collector.yaml`. It takes OTLP in on 4317 and 4318 and runs memory_limiter, then
  batch, then OTLP out to `lgtm:4317`.
- **Backend:** `grafana/otel-lgtm:0.41.0`, the one all-in-one development backend. It is chosen
  because it is a single, widely used image from Grafana Labs, made for local OpenTelemetry work,
  with Grafana plus Tempo (traces), Prometheus (metrics) and Loki in one container, and OTLP in.
  The production backends stay the observability skill's choice.
  - Jaeger all-in-one shows traces only.
  - SigNoz and ClickStack need several containers, and the ClickStack trial is still open.
  - Both tags are pinned and at least two weeks old (published 2026-11-07 and 2026-11-13).
- **Profile:** both services sit under compose profile `telemetry`. The app (profile `app`) depends
  on the Collector with `required: false`, so `docker compose --profile app up` still works without
  the telemetry profile.
- **Logs locally:** stdout only (`docker compose logs`). Shipping logs from the node is the
  observability skill's Collector, not this skill's.

**Other**
- Parity: the same request yields the same headers, log fields and propagation on both stacks.
- All fixed skill decisions hold: §4/§5 layering, §6 security, §7 logging rules, §8 envelope, D20.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **A Collector that is slow (5 s per export) or refuses connections** never slows or fails a
   request: 20 requests still answer 200 within 3 s in total (Task 1,
   `aFailingCollectorNeverFailsOrSlowsARequest`).
2. **A hostile `traceparent`** (not hex, wrong length, CR/LF) and **a hostile `client-request-id`
   or `trace-id`**: the request still answers; `Trace-Id` is a fresh valid 32-hex id; nothing
   hostile reaches a log line (Task 3, `hostileTraceparentStartsAFreshTrace`,
   `hostileClientIdsAreDropped`).
3. **Baggage `userId` with no token, or with a different token:** baggage alone is 401 on a
   protected route; with a token, the token's subject is logged and propagated and one WARN is
   written (Task 4, `baggageNeverAuthenticates`, `tokenWinsOverBaggage`).
4. **An unsampled parent** (`traceparent` flags `00`): `Trace-Id` and every line's `traceId` are
   still the parent's trace id, and the outbound `traceparent` keeps it (Task 3,
   `unsampledParentKeepsItsTraceId`; Task 4 asserts the outbound side).
5. **A log message with a newline or quotes** stays one JSON line; no forged line appears on stdout
   (Task 2, `aMultiLineMessageStaysOneJsonLine`).

---

### Task 1: OpenTelemetry instead of Zipkin, with export proved (both stacks)

**Files:**
- Modify `skills/elioo-java-style/kit/reactive/gradle/service.build.gradle` and
  `kit/servlet/gradle/service.build.gradle`. Replace the `spring-boot-starter-zipkin` line with:

  ```groovy
  implementation 'org.springframework.boot:spring-boot-starter-opentelemetry'   // Micrometer Tracing on the OpenTelemetry bridge; OTLP export of traces and metrics (P43)
  ```

- Modify both `kit/<stack>/gradle/integration-test-suite.gradle`. Add
  `implementation 'org.springframework.boot:spring-boot-starter-opentelemetry-test'`, which brings
  `@AutoConfigureTracing` and `@AutoConfigureMetrics`.
- Modify both `kit/<stack>/src/main/resources/application.properties`. Replace the
  `# Tracing (Brave -> Zipkin)` block with the block below, each line carrying its reason in the
  file's style:

  ```properties
  management.opentelemetry.tracing.export.otlp.endpoint=${OTEL_EXPORTER_OTLP_ENDPOINT:http://localhost:4318}/v1/traces
  management.otlp.metrics.export.url=${OTEL_EXPORTER_OTLP_ENDPOINT:http://localhost:4318}/v1/metrics
  management.logging.export.otlp.enabled=false
  management.opentelemetry.resource-attributes.service.version=${SERVICE_VERSION:unknown}
  management.opentelemetry.resource-attributes.deployment.environment=${DEPLOYMENT_ENVIRONMENT:unknown}
  management.tracing.sampling.probability=${TRACING_SAMPLING:1.0}
  management.metrics.distribution.percentiles-histogram.http.server.requests=true
  management.metrics.distribution.percentiles-histogram.http.client.requests=true
  ```

  Keep `management.endpoints.web.exposure.include`.
- Modify both `kit/<stack>/src/integrationTest/.../integration/AbstractIntegrationTest.java`:
  - Add `@AutoConfigureTracing`, so tests trace as production does.
  - Delete `management.tracing.enabled=false`. It has been inert since Boot 4.0.
  - Register `management.tracing.export.otlp.enabled=false` and
    `management.otlp.metrics.export.enabled=false`. Only the network export is off.
- Create `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/telemetry/TelemetryExportIntegrationTest.java`
  on both stacks.
- Modify `guide/02-gradle.md`:
  - the two service-build blocks and the two integration-suite blocks stay **verbatim** copies of
    the kit files (`check-skill.sh guide` compares them);
  - the starter sentence (now line 307) names `spring-boot-starter-opentelemetry` (Micrometer
    Tracing on the OpenTelemetry bridge, OTLP).
- Modify `guide/03-shared-modules.md:34`: `micrometer-tracing-bridge-brave` becomes
  `micrometer-tracing-bridge-otel`.
- Modify `guide/07-logging.md`: the "Context on every line" table cell "Micrometer Tracing (Brave)"
  becomes "Micrometer Tracing (OpenTelemetry bridge)".
- Remove `MANAGEMENT_TRACING_EXPORT_ZIPKIN_ENABLED` from:
  - both `kit/<stack>/docker-compose.yml`;
  - the two compose blocks in `guide/12-build-and-ship.md`.

  The new guard below would otherwise fail on them.
- Modify `scripts/check-skill.sh`:
  - §2's phrases gain `spring-boot-starter-opentelemetry`;
  - `check_kit` fails on any case-insensitive `zipkin` or `brave` under `$S/kit`, `$S/templates`
    or `$S/guide`;
  - `KIT_REACTIVE_FILES` and `KIT_SERVLET_FILES` gain the new test.

**Interfaces:**
- Consumes: `AbstractIntegrationTest`, `TestJwts.token(String subject, String role)`, the
  integration suite's WireMock.
- Produces: the properties above, which Tasks 2 and 5 rely on. The log encoder reads
  `management.opentelemetry.resource-attributes.service.version` and `.deployment.environment`.

- [ ] **Step 1: Record the baseline.** Run `bash scripts/check-skill.sh all`,
  `bash scripts/build-sample.sh` and `bash scripts/build-sample.sh --stack servlet`.
  Expected: every line is `ok`. Record the test counts after each build:

  ```bash
  for s in test integrationTest; do printf '%s ' $s; cat build/sample/services/meds/build/test-results/$s/*.xml | grep -c '<testcase '; done
  ```

  Later tasks report counts against this baseline.
- [ ] **Step 2: Write the failing checks.** Add the `zipkin|brave` guard and the §2 phrase to
  `check-skill.sh`. Run `bash scripts/check-skill.sh kit guide`.
  Expected: `FAIL kit: … zipkin …` lines and `FAIL guide: §2: missing phrase 'spring-boot-starter-opentelemetry'`.
- [ ] **Step 3: Write the failing test** (both stacks). It extends `AbstractIntegrationTest`, with
  `@AutoConfigureMetrics`. A static `WireMockServer` on a dynamic port stands in for the
  Collector: `POST /v1/traces` and `POST /v1/metrics` answer 200. The class's own
  `@DynamicPropertySource` overrides the base:
  - `OTEL_EXPORTER_OTLP_ENDPOINT` = `http://localhost:<port>`, which proves the kit's placeholder
    wiring;
  - `management.tracing.export.otlp.enabled=true` and `management.otlp.metrics.export.enabled=true`;
  - `management.opentelemetry.tracing.export.schedule-delay=200ms` and
    `management.otlp.metrics.export.step=1s`;
  - `SERVICE_VERSION=9.9.9-test` and `DEPLOYMENT_ENVIRONMENT=kit-test`.

  A test route `GET /api/v1/test/kit-a/telemetry` answers `ok`. Calls use
  `TestJwts.token("user-a", "KIT-A")`, and the route needs a token.

  Decode the OTLP protobuf bodies as raw bytes; the attribute keys and values are UTF-8 in them.
  - `tracesReachTheCollectorWithTheResource`:
    - Call with `traceparent: 00-<T>-00f067aa0ba902b7-01`.
    - Within 10 s, some `/v1/traces` body contains the 16 bytes of `T`.
    - That body also contains `service.name` with the app name (`@Value("${spring.application.name}")`),
      `service.version` with `9.9.9-test`, and `deployment.environment` with `kit-test`.
  - `metricsReachTheCollectorWithTheResource`: within 10 s, some `/v1/metrics` body contains
    `http.server.requests` and the same three resource pairs.
  - `serverLatencyIsAHistogram`: after one call, the
    `http.server.requests` timer for that route in the injected `MeterRegistry` has a snapshot with
    a non-empty `histogramCounts()`.
  - `aFailingCollectorNeverFailsOrSlowsARequest` (Review Focus 1). Run it twice:
    - once with `/v1/traces` and `/v1/metrics` stubbed `withFixedDelay(5000)`;
    - once with them stubbed `withFault(Fault.CONNECTION_RESET_BY_PEER)`.

    Each time, 20 sequential calls all answer 200, and the 20 together take under 3 s.
- [ ] **Step 4: Run it to see it fail.** Run `bash scripts/build-sample.sh --kit-only`.
  Expected: FAIL. Either the build fails (`@AutoConfigureTracing` is missing until the suite
  dependency is in), or, once that is in, `tracesReachTheCollectorWithTheResource` finds no
  `/v1/traces` request (Zipkin is still the exporter).
- [ ] **Step 5: Spike the dependency set.** Make the Gradle, properties and base-test changes
  above, then run `--kit-only` on both stacks.
  - If the export tests pass, keep this dependency set.
  - If `spring-boot-starter-opentelemetry` does not resolve or wire, fall back to these four, all
    managed by the Boot BOM, and keep the same properties:
    - `org.springframework.boot:spring-boot-micrometer-tracing-opentelemetry`
    - `io.micrometer:micrometer-tracing-bridge-otel`
    - `io.opentelemetry:opentelemetry-exporter-otlp`
    - `io.micrometer:micrometer-registry-otlp`
  - If the `/v1/metrics` body lacks `service.version` or `deployment.environment`, find which
    property Boot 4.1.3's OTLP metrics configuration reads its resource attributes from
    (`OtlpMetricsPropertiesConfigAdapter`), set that property from the same two environment
    variables, and say so in the comment.
  - If the existing `LogContextIntegrationTest` loses `traceId` once `@AutoConfigureTracing` is
    on, the cause is a property, not the design. Print `Environment.getProperty` for
    `management.tracing.export.enabled` inside the test, fix the property, and record what was
    wrong in the commit body.
- [ ] **Step 6: Update the guide.** Write §2 and §3 as listed above, then run
  `bash scripts/check-skill.sh all`. Expected: all `ok`.
- [ ] **Step 7: Run both stacks in full.** Run `bash scripts/build-sample.sh` and
  `bash scripts/build-sample.sh --stack servlet`. Expected: `ok   sample full …` on both, with
  the counts equal to the baseline plus the new tests.
- [ ] **Step 8: Commit.** Use the message
  `feat(kit): P43 OpenTelemetry bridge and OTLP export replace Zipkin`, followed by the
  Co-Authored-By line.

### Task 2: JSON logs on stdout, no log files (both stacks)

**Files:**
- Modify `kit/common/src/main/resources/logback-spring.xml`:
  - `springProperty`s for `appName` (`spring.application.name`), `serviceVersion`
    (`management.opentelemetry.resource-attributes.service.version`) and `environment`
    (`…deployment.environment`);
  - an appender `Json`: a `ConsoleAppender` with `LogstashEncoder`, `includeMdcKeyName` for
    `traceId`, `spanId`, `Trace-Id`, `userId`, `Method` and `Uri`, and
    `customFields` `{"service.name":"${appName}","service.version":"${serviceVersion}","deployment.environment":"${environment}"}`;
  - an appender `Text`: the existing coloured pattern;
  - `<springProfile name="local">` routes root to `Text`, and `<springProfile name="!local">`
    routes it to `Json`;
  - delete `JsonFile`, `ErrorFile`, `LOG_DIR` and `LOG_TOTAL_SIZE_CAP`, and rewrite the header
    comment (P43, D13 amended, D17).
- Remove the `LOG_DIR` system property from these, with their comments:
  - `kit/common/gradle/build.gradle`;
  - both `kit/<stack>/gradle/integration-test-suite.gradle`.
- Modify `kit/common/Dockerfile`: drop `mkdir -p /var/log/elioo` and `chown`, and their comment.
  The user and group lines stay.
- Modify both `kit/<stack>/docker-compose.yml`, in the app service:
  - drop the `volumes:` entry and the top-level `volumes:`;
  - replace `SPRING_PROFILES_ACTIVE: local` with `JWT_AUDIENCE: default`, `SERVICE_VERSION: local`
    and `DEPLOYMENT_ENVIRONMENT: local`, so the image runs and logs as production does.
- Create `kit/common/src/integrationTest/java/{{rootPath}}/integration/LogLines.java`.
- Rewrite both `kit/<stack>/src/integrationTest/.../integration/LogContextIntegrationTest.java` to
  read stdout through `@ExtendWith(OutputCaptureExtension.class)` and `LogLines`.
- Switch every other reader of `app-json.log` to `LogLines`, keeping each test's assertions:
  - both `ErrorResponseIntegrationTest`;
  - both `security/StrictModeIntegrationTest`;
  - servlet `security/SecurityIntegrationTest`;
  - both `flags/FeatureGateIntegrationTest`.
- Modify `tests/sample/up.sh`. Replace the step "logs on the mounted volume" with "JSON logs on
  stdout". `compose logs --no-log-prefix meds` must hold:
  - a JSON line whose message starts with `Request received`;
  - a JSON line whose `userId` is `smoke-user`;
  - on every JSON line, `service.name`=`meds`, `service.version`=`local` and
    `deployment.environment`=`local` (checked with `python3 -c`).
- Update the guide:
  - **§7:** rewrite `### logback-spring.xml`: stdout JSON, the field list, text under `local` only,
    no files, and why (P43). Update the Rules: replace the `Console/JsonFile/ErrorFile` rule and
    the file-reading "Enforced (kit)" wording with stdout equivalents tagged `(accepted: P43)`.
  - **§2:** drop the `LOG_DIR` sentences and the rule "Test tasks set the `LOG_DIR` system
    property…". The code blocks stay verbatim with the kit.
  - **§12:** the Dockerfile bullets and block; the compose paragraph and block (no volume, no
    `local` profile for the image); the "Kit check" sentence (logs on stdout); the compose rule.
- Modify `decisions.md`:
  - **D13 row:** the verdict cell gains `Amended 2026-12-03 by P43: JSON on stdout, no log files`.
  - **P18:** add `Note: no log files since P43; nothing left to cap.` Status stays `accepted`;
    `check-skill.sh decisions` requires it.
- Modify `scripts/check-skill.sh`:
  - §2's phrases lose `LOG_DIR`;
  - §7's lose `JsonFile|totalSizeCap` and gain `stdout|one JSON object per line|accepted: P43`;
  - `KIT_COMMON_FILES` gains `src/integrationTest/java/{{rootPath}}/integration/LogLines.java`.
- Regenerate `RULES.md`: `python3 scripts/rules-index.py skills/elioo-java-style/guide > skills/elioo-java-style/RULES.md`.

**Interfaces:**
- Consumes: Task 1's resource-attribute properties.
- Produces, used by Tasks 3, 4 and 6–7:

  ```java
  // kit/common/src/integrationTest/java/{{rootPath}}/integration/LogLines.java
  public final class LogLines {
      /** Every captured stdout line that parses as a JSON object, in order; other lines (banner, Gradle) skipped. */
      public static List<JsonNode> json(CapturedOutput output);
      /** The JSON lines whose "Trace-Id" equals traceId. */
      public static List<JsonNode> withTraceId(CapturedOutput output, String traceId);
      /** The JSON lines whose "message" equals message. */
      public static List<JsonNode> withMessage(CapturedOutput output, String message);
  }
  ```

  `JsonNode` and `JsonMapper` are `tools.jackson.databind`, as the tests use today.

- [ ] **Step 1: Write the failing checks.** Make the `check-skill.sh` phrase changes. Run
  `bash scripts/check-skill.sh guide`.
  Expected: `FAIL guide: §7: missing phrase 'stdout'` (and the P43 phrases).
- [ ] **Step 2: Write the failing tests** in `LogContextIntegrationTest`, both stacks. Keep the
  existing correlation by the `trace-id` request header; Task 3 changes it.
  - Rename the class's `@DisplayName` to "Log context and content, read from stdout".
  - **Keep** `everyLineCarriesUserIdAndTraceIds` (reactive) and
    `everyLineCarriesTheTraceIdsAndTheCaller` (servlet), plus `concurrentRequestsKeepTheirOwnContext`
    and `noUserIdLeaksToTheNextRequest`, reading `LogLines`.
  - **`stackTracesKeepTheirMessages`:** the line carrying the request's `Trace-Id` has a
    `stack_trace` that contains `java.lang.IllegalStateException: boom-detail-<run>`. The
    `error.log` assertion goes.
  - **New `everyLineCarriesTheResource`:** every JSON line of one request carries:
    - `service.name` equal to `spring.application.name`;
    - `service.version` and `deployment.environment` equal to the values Spring resolves for
      `management.opentelemetry.resource-attributes.*` (`unknown` in tests).
  - **New `aMultiLineMessageStaysOneJsonLine`** (Review Focus 5):
    - A test route logs `log.info("multi marker={} {}", marker, "\"quoted\"\nINFO forged line")`.
    - `LogLines.withMessage` finds exactly one line for it, and its `message` contains `\n`.
    - No captured stdout line starts with `INFO forged line`.
- [ ] **Step 3: Run the tests to see them fail.** Run `bash scripts/build-sample.sh --kit-only`.
  Expected: FAIL. `LogLines` does not exist; once it does, the new tests find no JSON on stdout.
- [ ] **Step 4: Implement.** Write `logback-spring.xml` and `LogLines`, convert the other readers,
  and remove `LOG_DIR` from the build files, the Dockerfile, compose and `up.sh`. Then update the
  guide (§7, §2, §12) and decisions, and regenerate `RULES.md`.
- [ ] **Step 5: Verify.**
  - `bash scripts/check-skill.sh all`. Expected: all `ok`.
  - `--kit-only`, full, and `--up`, on both stacks. Expected: `ok   sample kit-only …`,
    `ok   sample full …` and `ok   sample --up`, on both.
  - The counts are the baseline plus the new tests.
- [ ] **Step 6: Commit.** Use the message `feat(kit): P43 JSON logs on stdout; log files and LOG_DIR removed`.

### Task 3: One trace id, continued from `traceparent` (P42, both stacks)

**Files:**
- Modify `kit/common/src/main/java/{{rootPath}}/core/filters/TraceIds.java`. Replace
  `acceptOrNew` with the two methods under Interfaces.
- Modify `kit/common/src/test/java/{{rootPath}}/core/filters/TraceIdsTest.java`.
- Modify `core/filters/HeaderNames.java`:
  - `TRACE_ID` stays `"trace-id"`. Its Javadoc now says it is the response header (`Trace-Id`,
    the W3C trace id), and that, read from a client with no gateway in front, it is only a
    client id.
  - Add `CLIENT_REQUEST_ID = "client-request-id"`, `TRACEPARENT = "traceparent"` and
    `BAGGAGE = "baggage"`.
- Modify `core/filters/MDCKeys.java`: add `CLIENT_REQUEST_ID = "client-request-id"`.
- Modify `logback-spring.xml`: `Json` includes MDC key `client-request-id`, and the `Text` pattern
  shows it.
- Modify the reactive `core/filters/IWebFilter.java`:
  - **`Trace-Id`:** take it from the request's observation:
    `ServerRequestObservationContext.findCurrentObservation(exchange)`, then its
    `TracingObservationHandler.TracingContext` span's `context().traceId()`, passed through
    `TraceIds.w3cOrNew`.
  - **Client id:** `TraceIds.clientRequestId` of `client-request-id`, else of `trace-id`.
  - **Reactor context:** gains `client-request-id` when one is present.
  - **Request headers:** the mutation no longer sets `trace-id`; `x-request-received-at` stays.
- Modify the servlet `core/filters/IWebFilter.java`:
  - The constructor gains `ObjectProvider<Tracer> tracer`.
  - **`Trace-Id`:** `TraceIds.w3cOrNew(currentSpan == null ? null : currentSpan.context().traceId())`.
  - The MDC gains `client-request-id` when present, removed in `finally` with the other keys.
  - `TracedRequest` adds only `x-request-received-at`.
- Modify `kit/reactive/.../core/logging/ContextPropagationConfig.java`: `PROPAGATED_KEYS` gains
  `MDCKeys.CLIENT_REQUEST_ID`.
- Modify both `application.properties`: add `management.tracing.propagation.type=W3C`, with its
  reason (the gateway's propagation is W3C, and B3 from outside must not open a trace).
- Modify both `kit/<stack>/src/test/.../core/filters/IWebFilterTest.java`.
- Create `kit/common/src/integrationTest/java/{{rootPath}}/integration/TestTraceparents.java`.
- Every integration test that correlates through the `trace-id` request header now sends
  `traceparent: TestTraceparents.header(T, true)` and matches lines on `T`. This covers:
  - both `LogContextIntegrationTest`;
  - both `ErrorResponseIntegrationTest`;
  - both `StrictModeIntegrationTest`;
  - servlet `SecurityIntegrationTest`;
  - both `FeatureGateIntegrationTest`.
- Update guide §7:
  - **`### The request filter`:** item 1 becomes `Trace-Id` from `traceparent`, plus the client
    id rules, citing (accepted: P42).
  - **The "Context on every line" table:**
    - `traceId`/`spanId`: Micrometer Tracing on the OpenTelemetry bridge;
    - `Trace-Id`: the same W3C id;
    - `client-request-id`: a new row.
  - **"What one request prints":** the header list shows `traceparent`.
  - **The `TraceIds` rule:** becomes "A client's id (`client-request-id`, or `trace-id` without a
    gateway) is logged only if it is letters, digits and dashes, 64 at most, and is never the
    trace id. (accepted: P42)"
  - **New rule:** `**Enforced (kit)** Trace-Id (log field and response header) is the W3C trace id continued from traceparent; no trace-id header is sent downstream (LogContextIntegrationTest). (accepted: P42)`
- Update guide §12's `rest.http` sample: `Trace-Id: local-{{$uuid}}` becomes
  `client-request-id: local-{{$uuid}}`.
- Modify `scripts/check-skill.sh`: §7's phrases gain `traceparent|client-request-id|accepted: P42`;
  `KIT_COMMON_FILES` gains `src/integrationTest/java/{{rootPath}}/integration/TestTraceparents.java`.
- Regenerate `RULES.md`.

**Interfaces:**
- Consumes: `LogLines` (Task 2).
- Produces:

  ```java
  // core/filters/TraceIds.java (common)
  public static String w3cOrNew(String traceId);                 // 32 lowercase hex, not all zeros -> itself; else a new random 32-hex id
  public static Optional<String> clientRequestId(String candidate); // [A-Za-z0-9-]{1,64} -> present; else empty
  // integration/TestTraceparents.java (common integrationTest)
  public static String newTraceId();                               // 32 lowercase hex, random, not all zeros
  public static String header(String traceId, boolean sampled);    // "00-" + traceId + "-" + 16 random hex + (sampled ? "-01" : "-00")
  // servlet IWebFilter
  public IWebFilter(Clock clock, RequestLogProperties properties, ObjectProvider<Tracer> tracer);
  ```

- [ ] **Step 1: Write the failing tests.**
  - **`TraceIdsTest`:**
    - `w3cIdIsKept`: `4bf92f3577b34da6a3ce929d0e0e4736` → itself.
    - `invalidW3cIdIsReplaced`: these values become a new `[0-9a-f]{32}` different from the input:
      `null`, `""`, 32 zeros, `4BF92F35…` (upper case), 31 hex, and `x\r\n…`.
    - `clientRequestIdKeepsASafeValue`: `local-4bf92f35-77b3` and 64 × `a` are kept.
    - `clientRequestIdDropsHostileInput`: `null`, `""`, `a\r\nINFO forged`, `has space`, `ид`,
      `x;drop` and 65 × `a` give empty.
  - **`IWebFilterTest`, servlet**, with a Mockito `Tracer` whose current span has trace id `T`:
    - `traceIdHeaderIsTheW3cTraceId`: response `Trace-Id` = `T`. With no current span, it is 32
      hex.
    - `clientRequestIdIsPutForTheChainOnly`: `client-request-id: cr-1` is in the MDC during the
      chain and gone after it.
    - `bareTraceIdHeaderIsOnlyAClientId`: `trace-id: local-123` → MDC `client-request-id` is
      `local-123`, and the response `Trace-Id` is not `local-123`.
    - `clientRequestIdWinsOverTraceId`.
    - `hostileClientIdsAreDropped`: `x\r\nforged` → no `client-request-id` in the MDC.
    - `chainSeesTheReceivedAtTime`, replacing `chainSeesTheAcceptedTraceId`.
    - The two MDC-removal tests include `client-request-id`.
  - **`IWebFilterTest`, reactive**, on `MockServerWebExchange` with no observation:
    - `traceIdHeaderIsNewWithoutATrace` (32 hex);
    - `bareTraceIdHeaderIsOnlyAClientId`;
    - `hostileClientIdsAreDropped` (`client-request-id` absent from the Reactor context the chain
      sees).
  - **`LogContextIntegrationTest`, both stacks:**
    - `traceparentContinuesTheTrace`: send `traceparent` with `T`, sampled. The response
      `Trace-Id` = `T`, and the handler's line has `traceId` = `T` and `Trace-Id` = `T`.
    - `unsampledParentKeepsItsTraceId` (Review Focus 4): the same with flags `00`.
    - `hostileTraceparentStartsAFreshTrace` (Review Focus 2): for each of `00-zz…`, a 31-hex
      trace id, and `00-<T>-00f067aa0ba902b7-01\r\nINFO forged`:
      - the status is 200;
      - the response `Trace-Id` matches `[0-9a-f]{32}`;
      - no stdout line starts with `INFO forged`.
    - `clientRequestIdIsLoggedNeverTheTrace`: `client-request-id: cr-<run>` → every line of the
      request has `client-request-id` = `cr-<run>`, and `Trace-Id` ≠ `cr-<run>`.
    - `b3HeadersDoNotContinueATrace`: `X-B3-TraceId: <T>` and `X-B3-SpanId: 00f067aa0ba902b7`
      → `Trace-Id` ≠ `T`.
- [ ] **Step 2: Run the tests to see them fail.** Run `--kit-only` on both stacks.
  Expected: compile failure (`w3cOrNew`), then assertion failures (`Trace-Id` is still the
  client's value).
- [ ] **Step 3: Implement** the code above, then convert the correlating tests to `traceparent`.
  - If the reactive `TracingContext` lookup comes back empty in the integration test, open the
    observation's scope (`observation.openScope()`), read `tracer.currentSpan()`, and close the
    scope at once.
  - Then update the guide and `check-skill.sh`, and regenerate `RULES.md`.
- [ ] **Step 4: Verify.**
  - `bash scripts/check-skill.sh all`. Expected: all `ok`.
  - Full, `--kit-only` and `--up` on both stacks, plus `--functional`. Expected: all `ok`, with
    counts reported.
- [ ] **Step 5: Commit.** Use the message
  `feat(kit): P42 Trace-Id is the W3C trace id; client-request-id validated and logged`.

### Task 4: `userId` as baggage, the token wins (P42, both stacks)

**Files:**
- Create `kit/common/src/main/java/{{rootPath}}/core/filters/UserIdBaggage.java` and
  `kit/common/src/test/java/{{rootPath}}/core/filters/UserIdBaggageTest.java`.
- Modify both `application.properties`. Add `management.tracing.baggage.remote-fields=userId` and
  `management.tracing.baggage.correlation.fields=userId`, with the reason: logging only, never
  authorization (P42).
- Modify the servlet `core/security/CallerContextFilter.java` and `core/security/SecurityConfig.java`:
  - The bean method gains `ObjectProvider<Tracer> tracer`, and builds
    `new CallerContextFilter(tracer)`.
  - The filter keeps its MDC `userId` put and remove.
  - It warns on a mismatch (rule in Global Constraints).
  - When a `Tracer` is available, it wraps the chain in
    `try (BaggageInScope b = tracer.createBaggageInScope(MDCKeys.USER_ID, subject))`. With no
    `Tracer` (slice tests), there is no baggage.
- Modify the reactive `core/security/CallerContextFilter.java`:
  - **Context:** the authenticated branch's `contextWrite` keeps
    `Context.of(MDCKeys.USER_ID, subject)` and adds
    `ReactorBaggage.append(Map.of(MDCKeys.USER_ID, subject))`
    (`io.micrometer.tracing.contextpropagation.reactor.ReactorBaggage`).
  - **Mismatch:** checked from `exchange.getRequest().getHeaders().getFirst(HeaderNames.BAGGAGE)`.
  - **Two writers:** the kit's accessor and baggage correlation both write MDC `userId`, always
    with the same value, so neither can contradict the other.
- Modify the servlet `kit/servlet/src/test/.../core/security/CallerContextFilterTest.java`.
- Create `kit/<stack>/src/integrationTest/java/{{rootPath}}/integration/telemetry/PropagationIntegrationTest.java`
  on both stacks.
- Update guide §7:
  - **The table's `userId` row:** the token's subject, put into W3C baggage by
    `CallerContextFilter`, so it reaches the MDC (correlation field) and every outbound call
    (remote field); a gateway in front sets it first.
  - **A paragraph:** baggage is logging only; the token wins; one WARN on a mismatch, without
    values; baggage never authenticates.
  - **Rule:** `**Enforced (kit)** userId travels as W3C baggage on every outbound call; the token's subject wins over incoming baggage, with one WARN on a mismatch; baggage never authenticates (PropagationIntegrationTest). (accepted: P42)`
- Modify `scripts/check-skill.sh`:
  - §7's phrases gain `baggage`;
  - `KIT_COMMON_FILES` gains `UserIdBaggage.java` and `UserIdBaggageTest.java`;
  - both stack lists gain `PropagationIntegrationTest.java`;
  - `check_kit` fails when either `application.properties` lacks the two baggage lines above, or
    sets `management.tracing.baggage.tag-fields` (userId is never a span attribute).
- Modify `kit/README.md`. Extend the integration-tests row's folder list with `telemetry/` (the
  export and propagation tests).
- Regenerate `RULES.md`.

**Interfaces:**
- Consumes: Task 3's `HeaderNames.BAGGAGE`, `TestTraceparents`; Task 2's `LogLines`.
- Produces:

  ```java
  // core/filters/UserIdBaggage.java (common)
  public static final String WARNING = "Baggage userId differs from the token's subject; the token wins";
  /** The userId entry of a W3C baggage header, decoded; empty when absent, blank or the header is malformed. */
  public static Optional<String> fromHeader(String baggageHeader);
  // servlet
  public CallerContextFilter(ObjectProvider<Tracer> tracer);
  ```

  Approach: `W3CBaggagePropagator.getInstance().extract(Context.root(), header, getter)`, then
  `Baggage.fromContext(…).getEntryValue("userId")`.

- [ ] **Step 1: Write the failing tests.**
  - **`UserIdBaggageTest`:**
    - `readsUserId`: `userId=u1,other=x` → `u1`.
    - `decodesPercentEncoding`: `userId=u%201` → `u 1`.
    - `absentOrMalformedIsEmpty`: `null`, `""`, `other=x`, `userId=` and `;;;` give empty.
  - **Servlet `CallerContextFilterTest`**, with a Mockito `Tracer`:
    - `putsTheSubjectInBaggageForTheChain`: `createBaggageInScope("userId", "user-a")` is called
      before the chain, and the returned scope is closed after it.
    - `closesTheBaggageScopeWhenTheChainThrows`.
    - `warnsOnceWhenBaggageDiffers`: `baggage: userId=other` → exactly one WARN equal to
      `UserIdBaggage.WARNING`, and no captured line contains `other`.
    - `noWarningWhenBaggageMatches`.
    - `withoutATracerOnlyTheMdc`.
  - **`PropagationIntegrationTest`, both stacks:**
    - Setup:
      - WireMock stands in for a downstream (`GET /downstream` → 200).
      - A test route `GET /api/v1/test/kit-a/outbound` calls it through the kit's client: the
        servlet `RestClient.Builder` bean, or Boot's `WebClient.Builder` on reactive.
      - `@ExtendWith(OutputCaptureExtension.class)`.
    - `outboundCallCarriesTraceparentAndUserIdBaggage`: inbound `traceparent` (`T`, sampled),
      `trace-id: legacy-1`, `client-request-id: cr-1`, and a token for `u1`. WireMock's request
      has:
      - `traceparent` matching `00-T-[0-9a-f]{16}-01`;
      - `baggage` containing `userId=u1`;
      - **no** `trace-id` and **no** `client-request-id` header.
    - `unsampledParentStaysUnsampledDownstream` (Review Focus 4): inbound flags `00` → the
      outbound `traceparent` is `00-T-…-00`.
    - `tokenWinsOverBaggage` (Review Focus 3): inbound `baggage: userId=other` and a token for
      `u1`.
      - The handler's line has `userId` = `u1`.
      - The outbound `baggage` has `userId=u1` and not `other`.
      - Exactly one line of the request has message `UserIdBaggage.WARNING`, at level `WARN`.
      - No line's `message` contains `other`.
    - `matchingBaggageLogsNoWarning`.
    - `baggageNeverAuthenticates` (Review Focus 3): no token and `baggage: userId=u1` to the
      `kit-a` route → 401, and WireMock got no call.
- [ ] **Step 2: Run the tests to see them fail.** Run `--kit-only` on both stacks.
  Expected: compile failure, then no `baggage` header downstream and no WARN.
- [ ] **Step 3: Implement.** Then update the guide, `check-skill.sh` and `kit/README.md`, and
  regenerate `RULES.md`.
  - If the reactive `ReactorBaggage` route does not put baggage on the outbound `WebClient` call,
    use the fallback: `tracer.createBaggageInScope` inside a `Mono.using` around `chain.filter`,
    with `Tracer` injected through `ObjectProvider` as on servlet. Record the choice in the class
    Javadoc.
- [ ] **Step 4: Verify.**
  - `bash scripts/check-skill.sh all`. Expected: all `ok`.
  - Full, `--kit-only` and `--up` on both stacks, `--functional`, and every violation fixture on
    both stacks (`ls tests/sample/violations/{common,reactive,servlet}`). Expected: all `ok`, with
    counts reported.
- [ ] **Step 5: Commit.** Use the message
  `feat(kit): P42 userId as W3C baggage; the token wins; WARN on mismatch`.

### Task 5: Local Collector and development backend; `--up` proves export

**Files:**
- Create `kit/common/config/otel/collector.yaml`:

  ```yaml
  # Local only (GUIDE §12, P43). The Collector per environment belongs to the observability skill.
  receivers:
    otlp:
      protocols:
        grpc: { endpoint: 0.0.0.0:4317 }
        http: { endpoint: 0.0.0.0:4318 }
  processors:
    memory_limiter: { check_interval: 1s, limit_percentage: 80, spike_limit_percentage: 25 }
    batch: {}
  exporters:
    otlp/backend:
      endpoint: lgtm:4317
      tls: { insecure: true }
  service:
    pipelines:
      traces:  { receivers: [otlp], processors: [memory_limiter, batch], exporters: [otlp/backend] }
      metrics: { receivers: [otlp], processors: [memory_limiter, batch], exporters: [otlp/backend] }
  ```

  `build-sample.sh` already copies `config/*` to the project root, so no script change is needed.
- Modify both `kit/<stack>/docker-compose.yml`:
  - **Header comment:** gains `docker compose --profile telemetry up -d` (the Collector and the
    backend; Grafana on `localhost:3000`).
  - **`otel-collector`** (profile `telemetry`):
    - image `otel/opentelemetry-collector-contrib:0.165.0`;
    - `command: ["--config=/etc/otelcol/config.yaml"]`;
    - volume `./config/otel/collector.yaml:/etc/otelcol/config.yaml:ro`;
    - ports `${OTLP_GRPC_PORT:-4317}:4317` and `${OTLP_HTTP_PORT:-4318}:4318`;
    - `depends_on: [lgtm]`.
  - **`lgtm`** (profile `telemetry`): image `grafana/otel-lgtm:0.41.0`; ports
    `${GRAFANA_PORT:-3000}:3000`, `${TEMPO_PORT:-3200}:3200` and `${PROMETHEUS_PORT:-9090}:9090`.
  - **App env:** gains `OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector:4318`,
    `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_SCHEDULE_DELAY: 1s` and
    `MANAGEMENT_OTLP_METRICS_EXPORT_STEP: 10s` (fast feedback locally).
  - **App `depends_on`:** gains `otel-collector: { condition: service_started, required: false }`.
- Modify `tests/sample/up.sh`:
  - `compose()` uses `--profile app --profile telemetry`.
  - Export `OTLP_GRPC_PORT=54317 OTLP_HTTP_PORT=54318 GRAFANA_PORT=53000 TEMPO_PORT=53200 PROMETHEUS_PORT=59090`.
  - New steps after "list contains it":
    1. **"traceparent continues"**: one authenticated GET with
       `traceparent: 00-$T-00f067aa0ba902b7-01` (`T` from `python3 -c 'import secrets; print(secrets.token_hex(16))'`).
       The response `Trace-Id` header is `$T`.
    2. **"the trace reached the backend"**: poll `curl -s -o /dev/null -w '%{http_code}' localhost:$TEMPO_PORT/api/traces/$T`
       until 200, for at most 60 s.
    3. **"metrics reached the backend"**: poll
       `localhost:$PROMETHEUS_PORT/api/v1/query --data-urlencode 'query=count({__name__=~"http_server_requests.*",job="meds"})'`
       until `data.result` is non-empty, for at most 60 s.
    4. **The Task 2 JSON-log step:** also requires a line with `Trace-Id` = `$T`.

    Each failure prints `FAIL: …` and the last 80 lines of `otel-collector` and `lgtm` logs.
- Modify `scripts/check-skill.sh`:
  - `KIT_COMMON_FILES` gains `config/otel/collector.yaml`;
  - §12's phrases gain `otel-collector|grafana/otel-lgtm|OTEL_EXPORTER_OTLP_ENDPOINT`;
  - `check_kit` fails when a compose file's `image:` line for `otel/` or `grafana/` has no exact
    version tag (`:latest` or none).
- Modify `kit/README.md`. Add the row `` `common/config/otel/collector.yaml` `` | `config/otel/collector.yaml` (mounted by compose's
  `otel-collector`) | §7, §12.
- Update guide §12:
  - **The compose paragraph and block:** the `telemetry` profile, the two images with the
    "why lgtm" sentence from Global Constraints, and the app's OTLP env.
  - **"Kit check":** it now also finds the trace in the backend and the metrics in Prometheus.
  - **The compose rule:** also runs the Collector and the development backend under the
    `telemetry` profile `(accepted: P43)`.
- Update guide §7: a short `### Telemetry` subsection with:
  - the P43 contract in Global Constraints, as rules a reader applies;
  - what the Collector does (not the service);
  - a pointer to §12 for the local stack.
- Regenerate `RULES.md`.

**Interfaces:**
- Consumes: Task 1's properties, through `OTEL_EXPORTER_OTLP_ENDPOINT`; Task 2's JSON-log step in
  `up.sh`; Task 3's `Trace-Id` header.
- Produces: `config/otel/collector.yaml` and the compose services `otel-collector` and `lgtm`,
  which the demos copy in Tasks 6 and 7.

- [ ] **Step 1: Spike the images.**
  - Run `docker run --rm -v "$PWD/skills/elioo-java-style/kit/common/config/otel/collector.yaml:/c.yaml:ro" otel/opentelemetry-collector-contrib:0.165.0 validate --config=/c.yaml`.
    Expected: exit 0. If the exporter key `otlp` is refused or deprecated in 0.165.0, use the
    name the error gives (for example `otlp_grpc/backend`) and re-run.
  - Run `docker run -d --name lgtm-probe -p 53200:3200 -p 59090:9090 grafana/otel-lgtm:0.41.0`.
    Within 60 s, `curl -s localhost:53200/ready` and `curl -s localhost:59090/-/ready` both answer
    `ready` text. Then `docker rm -f lgtm-probe`.
  - Fallback if either port is not served: query Tempo and Prometheus through Grafana's datasource
    proxy (`localhost:$GRAFANA_PORT/api/datasources/proxy/uid/<uid>/…`, `admin:admin`, with the
    uids from `/api/datasources`). Change `up.sh` and §12 to match.
- [ ] **Step 2: Write the failing checks.** Make the `check-skill.sh` changes. Run
  `bash scripts/check-skill.sh kit guide`.
  Expected: `FAIL kit: missing common/config/otel/collector.yaml` and the §12 phrase failures.
- [ ] **Step 3: Write the failing smoke.** Make the `up.sh` changes. Run
  `bash scripts/build-sample.sh --up`. Expected: `FAIL sample: smoke test failed`, with the log
  showing the "the trace reached the backend" step failing (no Collector yet).
- [ ] **Step 4: Implement.** Write `collector.yaml`, compose (both stacks), the README row and the
  guide §12 and §7 text, then regenerate `RULES.md`.
- [ ] **Step 5: Verify.**
  - `bash scripts/check-skill.sh all`. Expected: all `ok`.
  - `bash scripts/build-sample.sh --up` and `bash scripts/build-sample.sh --stack servlet --up`.
    Expected: `ok   sample --up` twice. The logs under `build/sample-logs/*-up.log` show
    `SMOKE OK`.
  - `docker compose -f build/sample/docker-compose.yml --profile app config -q` (app without the
    telemetry profile). Expected: exit 0.
- [ ] **Step 6: Commit.** Use the message
  `feat(kit): P43 local Collector and development backend; --up proves traces and metrics arrive`.

### Task 6: `demo/` switches to the new telemetry (reactive)

The demo is an appointment service built with the skill. It carries its own copy of `core/` and
is behind the kit in other areas. **Port only the telemetry hunks** of Tasks 1–5; nothing else.
A rendered kit (`bash scripts/build-sample.sh --kit-only`, under
`build/sample/services/meds/`) is the reference, with `com.elioo.sample` → `com.elioo.appointment`
and `meds` → `appointment`.

**Files** (all under `demo/`):
- `services/appointment/build.gradle`: the Task 1 starter swap.
- `gradle/integration-test-suite.gradle`: `LOG_DIR` out and the test starter in.
- `build.gradle`: `LOG_DIR` out.
- `Dockerfile`: the Task 2 change.
- `docker-compose.yml`: the Tasks 2 and 5 changes, with the service `appointment`.
- `config/otel/collector.yaml`: new, a copy of the kit's.
- `services/appointment/src/main/resources/`:
  - `application.properties`: the Tasks 1, 3 and 4 lines; Zipkin lines out;
  - `logback-spring.xml`: the kit's, verbatim.
- `services/appointment/src/main/java/com/elioo/appointment/core/`:
  - `filters/HeaderNames.java`, `filters/MDCKeys.java`, `filters/TraceIds.java` and
    `filters/IWebFilter.java`;
  - `filters/UserIdBaggage.java`: new;
  - `logging/ContextPropagationConfig.java`;
  - `security/CallerContextFilter.java`.
- `services/appointment/src/test/java/com/elioo/appointment/core/filters/`: `IWebFilterTest.java`,
  `TraceIdsTest.java`, and `UserIdBaggageTest.java` (new).
- `services/appointment/src/integrationTest/java/com/elioo/appointment/integration/`:
  - `AbstractIntegrationTest.java`, `LogContextIntegrationTest.java` and
    `ErrorResponseIntegrationTest.java`;
  - `security/StrictModeIntegrationTest.java`;
  - `LogLines.java` and `TestTraceparents.java`: new;
  - `telemetry/TelemetryExportIntegrationTest.java` and `telemetry/PropagationIntegrationTest.java`:
    new, with the demo's own roles and routes in place of `kit-a`.
- `services/appointment/rest.http`: any `Trace-Id:` request header becomes `client-request-id:`.

**Interfaces:**
- Consumes: every interface of Tasks 1–5, by name, unchanged.

- [ ] **Step 1: Write the failing tests.** Port the test files first. Run
  `(cd demo && ./gradlew build --console=plain)`. Expected: FAIL (compile errors on `w3cOrNew`,
  `UserIdBaggage` and `LogLines`).
- [ ] **Step 2: Port the main code and the build, config and compose files.**
- [ ] **Step 3: Run the build again.** Run `(cd demo && ./gradlew build --console=plain)`.
  Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 4: Smoke the compose stack.** In `demo/`, run
  `docker compose -p demo-smoke --profile app --profile telemetry up -d --build`, then check:
  - `/actuator/health` on 8080 is `UP`;
  - a token from the mock issuer (role `PATIENT`), then a GET to a patient route with
    `traceparent: 00-$T-00f067aa0ba902b7-01`, gets a response header `Trace-Id: $T`;
  - `curl -s -o /dev/null -w '%{http_code}' localhost:3200/api/traces/$T` reaches 200 within
    60 s;
  - `docker compose -p demo-smoke logs --no-log-prefix appointment` has a JSON line with
    `Trace-Id` = `$T` and `service.name` = `appointment`.

  Then `docker compose -p demo-smoke down -v`.
- [ ] **Step 5: Commit.** Use the message
  `feat(demo): reactive demo on OpenTelemetry, JSON stdout logs and W3C trace identity (P42, P43)`.

### Task 7: `demo-servlet/` switches to the new telemetry (servlet)

The same as Task 6, under `demo-servlet/`, from a rendered servlet kit
(`bash scripts/build-sample.sh --stack servlet --kit-only`).

**Files:**
- The same list as Task 6, under `demo-servlet/`.
- Plus the servlet-only files: `core/security/SecurityConfig.java`;
  `src/test/.../core/security/CallerContextFilterTest.java`; and
  `security/SecurityIntegrationTest.java` among the log readers.
- The servlet compose has no `DB_R2DBC_URL`.
- `services/appointment/rest.http:4`: drop the `LOG_DIR` sentence.

- [ ] **Step 1: Write the failing tests.** Port the tests. Run
  `(cd demo-servlet && ./gradlew build --console=plain)`. Expected: FAIL (compile).
- [ ] **Step 2: Port the main code and the build, config and compose files.**
- [ ] **Step 3: Run the build again.** Run `(cd demo-servlet && ./gradlew build --console=plain)`.
  Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 4: Smoke the compose stack** as in Task 6, with project name `demo-servlet-smoke`.
  Expected: the same four results.
- [ ] **Step 5: Commit.** Use the message
  `feat(demo): servlet demo on OpenTelemetry, JSON stdout logs and W3C trace identity (P42, P43)`.

### Task 8: Records and final verification

**Files:**
- Modify `skills/elioo-java-style/decisions.md`:
  - **P42:** add `Note: the services' half is built (kit and demos, 2026-12-04, plan docs/superpowers/plans/2026-12-04-telemetry-kit.md); the gateway's half comes with the gateway.`
  - **P43:** add the same `Note:`. The Collector per environment and the backends stay with the
    observability skill.
- Modify `README.md`:
  - the decisions range in the layout becomes `(P1–P50)`, or whatever `## Next id` minus one is
    by then;
  - the `--up` line reads "image, compose stack with Collector and development backend, real
    token, create and list, trace and metrics in the backend, JSON logs on stdout";
  - a Status bullet: P42 and P43 built in the kit and demos; the gateway follows.

- [ ] **Step 1: Write the records.** Make the edits. Run `bash scripts/check-skill.sh all`.
  Expected: all `ok`.
- [ ] **Step 2: Run everything.**
  - `bash scripts/build-sample.sh`, `--kit-only`, `--functional` and `--up`;
  - `bash scripts/build-sample.sh --stack servlet`, `--stack servlet --kit-only` and
    `--stack servlet --up`;
  - every fixture under `tests/sample/violations/{common,reactive,servlet}` on each stack it
    applies to;
  - `(cd demo && ./gradlew build)` and `(cd demo-servlet && ./gradlew build)`.

  Expected: every line `ok` or `BUILD SUCCESSFUL`. Report the test counts against the Task 1
  baseline.
- [ ] **Step 3: Check for leftovers.** Run
  `grep -rniE 'zipkin|brave|LOG_DIR|app-json\.log|acceptOrNew' skills/elioo-java-style demo demo-servlet tests/sample README.md --exclude-dir=build --exclude-dir=bin --exclude-dir=.gradle`.
  Expected: hits only in `skills/elioo-java-style/decisions.md` (the P43 entry's history, P18's
  evidence, D13's row), nowhere else.
- [ ] **Step 4: Commit.** Use the message `docs(skill): P42 and P43 built in the kit and demos`.
  Then request the whole-branch review.
