## 12. Build and ship

`./gradlew build` runs every gate. CI runs the same command.

### Gates

| Gate | What it checks | Config |
|---|---|---|
| Tests | Unit tests (`test`) and Testcontainers tests (`integrationTest`, needs Docker) | `tasks.named('test')`, `testing.suites` (§2) |
| Spotless | Import order (`java`, `javax`, `jakarta`, `org`, `com`, others), unused imports, trailing whitespace, final newline, 4-space indent | `spotless { java { … } }` (kit `gradle/spotless.gradle`) |
| Checkstyle | No `.block()` in main code (reactive; except in an `adapter/in/messaging/*Listener`, §16, and `.block(Duration)` in an `adapter/in/schedule/*Job`, §19), no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, file ≤ 900 lines, method ≤ 120, parameters ≤ 13 (limits only go down); off for test sources | `config/checkstyle/checkstyle.xml` |
| ArchUnit | Layers and which suffix lives in which package | `ArchitectureTest` |
| JaCoCo | Floor of 70% line / 50% branch, raised over time | `jacocoTestCoverageVerification` |
| SonarQube | Quality gate; CI waits for it | `sonar.qualitygate.wait=true` |

`./gradlew spotlessApply` fixes formatting. If ArchUnit or Checkstyle refuses, the code
moves, not the rule.

### Dockerfile

Fixed shape (decided: D14):

- Two stages. The builder runs the project's own Gradle wrapper on `eclipse-temurin:25-jdk`, so
  the Gradle version lives in one place (`gradle-wrapper.properties`) and no image tag can
  disagree with it.
- Build files are copied and dependencies resolved **before** the source: a source change does
  not download the world again.
- Spring Boot's own layers (`java -Djarmode=tools -jar app.jar extract --layers`):
  dependencies, loader, snapshot dependencies, application, in that order.
- A non-root user, `USER 10001`. It writes no file: logs go to stdout (§7, accepted: P43).
- `-XX:MaxRAMPercentage=75`: the heap follows the container's memory limit.
- No secrets or env files in the image; no `HEALTHCHECK` (the JRE image has no curl): the
  orchestrator probes `/actuator/health` over HTTP.

```dockerfile
# syntax=docker/dockerfile:1
# GUIDE §12 (decided: D14). Two stages: Gradle builds the jar; a layered copy runs on the JRE as
# a non-root user. Build context: the repository root.
# Single-module repo: drop "services/health-record/" from the paths and ":services:health-record" from the tasks.

# --- build ---------------------------------------------------------------------------------
# The project's own wrapper picks the Gradle version (gradle/wrapper/gradle-wrapper.properties),
# so the image and the build never disagree about it.
FROM eclipse-temurin:25-jdk AS builder
WORKDIR /workspace

# Build files first: dependency resolution is cached until one of them changes.
# The Gradle cache is sharing=locked: images built side by side (compose) take turns on it
# instead of timing out on Gradle's lock.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY config ./config
COPY services/health-record/build.gradle services/health-record/build.gradle
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :services:health-record:dependencies --no-daemon -q > /dev/null

COPY services/health-record/src services/health-record/src
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew :services:health-record:bootJar -x test --no-daemon -q

# Spring Boot's own layering: dependencies change rarely, the application often.
RUN java -Djarmode=tools -jar services/health-record/build/libs/health-record.jar extract --layers --destination extracted

# --- run -----------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre
WORKDIR /app

# A non-root user.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --no-create-home app

COPY --from=builder /workspace/extracted/dependencies/ ./
COPY --from=builder /workspace/extracted/spring-boot-loader/ ./
COPY --from=builder /workspace/extracted/snapshot-dependencies/ ./
COPY --from=builder /workspace/extracted/application/ ./

USER 10001
EXPOSE 8080

# No secrets or env files baked in: configuration comes from the environment.
# No HEALTHCHECK: the JRE image has no curl; the orchestrator probes /actuator/health over HTTP.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "health-record.jar"]
```

### docker-compose.yml (local)

`docker compose up -d` starts Postgres and the mock OAuth2 issuer (§6) and the service runs from
the IDE; `--profile app` also runs the service's image. The image runs as production does: no
`local` profile, so it logs JSON on stdout (`docker compose logs <service>`), with
`SERVICE_VERSION` and `DEPLOYMENT_ENVIRONMENT` set to `local` and the mock issuer's audience in
`JWT_AUDIENCE`. There is no log volume: the service writes no file (§7, accepted: P43).

`--profile telemetry` adds the local OpenTelemetry Collector and a development backend
(accepted: P43); Grafana answers on `localhost:3000`. With both profiles,
`docker compose --profile app --profile telemetry up -d`, the image runs with telemetry. An IDE
run (the `local` profile) exports to `localhost:4318` too: without the `telemetry` profile it logs
exporter errors, and its requests still answer.

- `otel-collector` (`otel/opentelemetry-collector-contrib:0.165.0`) is configured by
  `config/otel/collector.yaml`: OTLP in on 4317 (gRPC) and 4318 (HTTP), then `memory_limiter`,
  then `batch`, then OTLP out to `lgtm:4317`. Traces and metrics only; logs stay on stdout.
- `lgtm` (`grafana/otel-lgtm:0.41.0`) is the one development backend. It is a single, widely used
  image from Grafana Labs, made for local OpenTelemetry work, with Grafana plus Tempo (traces),
  Prometheus (metrics) and Loki in one container, and OTLP in. Jaeger all-in-one shows traces
  only; SigNoz and ClickStack need several containers. The production backends stay the
  observability skill's choice.
- The app sends to the Collector: `OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector:4318`, with
  spans every second and metrics every 10 s for fast feedback
  (`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_SCHEDULE_DELAY: 1s`, `MANAGEMENT_OTLP_METRICS_EXPORT_STEP: 10s`).
  It depends on the Collector with `required: false`, so `--profile app` alone still starts; its
  exports then find no one, which never slows or fails a request (§7).
- Both images are pinned to an exact version; `scripts/check-skill.sh` refuses `:latest` or no tag.
- Every published port binds `127.0.0.1` (`"127.0.0.1:${APP_PORT:-8080}:8080"`), never every
  interface: the compose files hold local passwords, and the mock issuer gives any caller a token
  with any role. `scripts/check-skill.sh` refuses a mapping without the address.

```yaml
# GUIDE §6, §12. Local only.
#   docker compose up -d                 Postgres and the mock OAuth2 issuer; run the app from the IDE
#   docker compose --profile app up -d   the same, plus the service's image
#   docker compose --profile telemetry up -d
#                                        Postgres and the mock issuer, plus the OpenTelemetry Collector
#                                        and the development backend (traces, metrics); Grafana on
#                                        localhost:3000; run the app from the IDE
#   docker compose --profile app --profile telemetry up -d
#                                        all of it: the service's image, with telemetry
# A token for any caller (the subject is the client_id):
#   curl -s -X POST localhost:8090/default/token -d grant_type=client_credentials -d client_id=user-a -d client_secret=any -d role=PATIENT
# The mock names itself after the host the token request used, so a token for the app running
# in compose is fetched with -H "Host: mock-auth:8080".
services:
  postgres:
    image: postgres:17-alpine
    # Logical decoding on for every service, so one can join analytics without a restart (P52, R17).
    command: ["postgres", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=1GB"]
    environment:
      POSTGRES_DB: health_record
      POSTGRES_USER: elioo
      POSTGRES_PASSWORD: elioo            # local only
    ports:
      - "127.0.0.1:${POSTGRES_PORT:-5433}:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U elioo -d health_record"]
      interval: 2s
      retries: 30

  mock-auth:
    image: ghcr.io/navikt/mock-oauth2-server:7.0.1
    ports:
      - "127.0.0.1:${AUTH_PORT:-8090}:8080"
    environment:
      # A token request with role=DOCTOR (or any role) gets "roles": ["DOCTOR"]; the service checks
      # it against the route's role segment (GUIDE §6, accepted: P20). $$ keeps compose's hands off.
      JSON_CONFIG: >-
        {"interactiveLogin": false, "tokenCallbacks": [{"issuerId": "default", "tokenExpiry": 300,
        "requestMappings": [{"requestParam": "role", "match": "*",
        "claims": {"sub": "$${clientId}", "aud": ["default"], "roles": ["$${role}"]}}]}]}

  health-record:
    profiles: ["app"]
    build: .
    image: ${IMAGE:-health-record:local}
    depends_on:
      postgres:
        condition: service_healthy
      mock-auth:
        condition: service_started
      # Optional: without the telemetry profile the app still starts; its exports just find no one.
      otel-collector:
        condition: service_started
        required: false
    environment:
      JWT_AUDIENCE: default
      SERVICE_VERSION: local
      DEPLOYMENT_ENVIRONMENT: local
      DB_R2DBC_URL: r2dbc:postgresql://postgres:5432/health_record
      DB_JDBC_URL: jdbc:postgresql://postgres:5432/health_record
      DB_USERNAME: elioo
      DB_PASSWORD: elioo
      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI: http://mock-auth:8080/default
      OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector:4318
      # Fast feedback locally: spans leave every second, metrics every 10 s (defaults 5 s and 1 min).
      MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_SCHEDULE_DELAY: 1s
      MANAGEMENT_OTLP_METRICS_EXPORT_STEP: 10s
    ports:
      - "127.0.0.1:${APP_PORT:-8080}:8080"

  # GUIDE §7, §12 (accepted: P43). Local only: the Collector per environment belongs to the
  # observability skill. OTLP in on 4317 (gRPC) and 4318 (HTTP); out to the backend.
  otel-collector:
    profiles: ["telemetry"]
    image: otel/opentelemetry-collector-contrib:0.165.0
    command: ["--config=/etc/otelcol/config.yaml"]
    volumes:
      - ./config/otel/collector.yaml:/etc/otelcol/config.yaml:ro
    ports:
      - "127.0.0.1:${OTLP_GRPC_PORT:-4317}:4317"
      - "127.0.0.1:${OTLP_HTTP_PORT:-4318}:4318"
    depends_on: [lgtm]

  # The development backend: Grafana with Tempo (traces), Prometheus (metrics) and Loki in one
  # container, OTLP in. Production backends are the observability skill's choice.
  lgtm:
    profiles: ["telemetry"]
    image: grafana/otel-lgtm:0.41.0
    ports:
      - "127.0.0.1:${GRAFANA_PORT:-3000}:3000"
      - "127.0.0.1:${TEMPO_PORT:-3200}:3200"
      - "127.0.0.1:${PROMETHEUS_PORT:-9090}:9090"
```

```yaml
# config/otel/collector.yaml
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
  # otlp_grpc: OTLP over gRPC (0.165.0 warns that the older name, otlp, is deprecated).
  otlp_grpc/backend:
    endpoint: lgtm:4317
    tls: { insecure: true }
service:
  pipelines:
    traces:  { receivers: [otlp], processors: [memory_limiter, batch], exporters: [otlp_grpc/backend] }
    metrics: { receivers: [otlp], processors: [memory_limiter, batch], exporters: [otlp_grpc/backend] }
```

On the servlet stack the file is the same without `DB_R2DBC_URL`: the app and Liquibase share one
JDBC `DataSource`, and the pool sizes keep the defaults stated in `application.properties` (§9).
The service's environment is then:

```yaml
    environment:
      JWT_AUDIENCE: default
      SERVICE_VERSION: local
      DEPLOYMENT_ENVIRONMENT: local
      DB_JDBC_URL: jdbc:postgresql://postgres:5432/health_record
      DB_USERNAME: elioo
      DB_PASSWORD: elioo
      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUERURI: http://mock-auth:8080/default
      OTEL_EXPORTER_OTLP_ENDPOINT: http://otel-collector:4318
      MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_SCHEDULE_DELAY: 1s
      MANAGEMENT_OTLP_METRICS_EXPORT_STEP: 10s
```

Kit: `kit/reactive/docker-compose.yml`, `kit/servlet/docker-compose.yml`,
`kit/common/config/otel/collector.yaml`.

Kit check: `scripts/build-sample.sh --up` builds the image, checks it runs as uid 10001, starts
this stack with the `app` and `telemetry` profiles, fetches a token from the mock issuer, creates
and lists a record through the API, and sends one request with a `traceparent` whose trace id comes
back as `Trace-Id`. It then finds that trace in the backend (Tempo) and the service's
`http_server_requests` metrics in Prometheus, both through the Collector, and finds the request
lines, with the caller's `userId` and that `Trace-Id`, in the JSON logs on the container's stdout,
every line carrying `service.name`, `service.version` and `deployment.environment`. Every
non-blank line on that stdout must be a JSON object: a banner or a Logback status line fails the
smoke test. The container's stderr (the JVM's own warnings) is not read.

### GitHub Actions

`.github/workflows/ci-cd.yml`: on every push, `./gradlew clean check` (Docker is available,
so Testcontainers works); on `main`, the Sonar gate, then the image to GHCR tagged with the
commit SHA; one deploy at a time.

```yaml
concurrency:
  group: deploy-${{ github.ref }}
  cancel-in-progress: false        # one deploy at a time

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '25' }
      - uses: gradle/actions/setup-gradle@v4
      - run: ./gradlew clean check
      - run: ./gradlew sonar -Dsonar.qualitygate.wait=true
        if: github.ref == 'refs/heads/main'
        env: { SONAR_TOKEN: '${{ secrets.SONAR_TOKEN }}' }
  image:
    needs: build
    if: github.ref == 'refs/heads/main'
    permissions: { contents: read, packages: write }
    # docker login ghcr.io, build, push ghcr.io/<repo, lower-cased>:<sha>
```

The image name is the repository's, lower-cased: a registry refuses upper case, and
`github.repository` keeps the owner's (`IMAGE="ghcr.io/${GITHUB_REPOSITORY,,}:${GITHUB_SHA}"`).
A repository of several services runs the image job once per service (a matrix), each with
`--build-arg SERVICE=<name>` and its own image, `ghcr.io/<repo>/<name>:<sha>`; the demos do.

Kit: `kit/common/.github/workflows/ci-cd.yml`, `kit/common/Dockerfile`.

### Configuration

- `application.properties` holds shared defaults; every secret, URL and credential comes
  from an environment variable (`${DB_PASSWORD}`); nothing secret is committed.
- Profiles: `local`, `dev`, `staging`, `prod` (`application-<profile>.properties`), chosen
  by `SPRING_PROFILES_ACTIVE` and nothing else: **no default profile**. A production start that
  forgot the variable would otherwise load `application-local.properties`, whose mock issuer and
  audience satisfy the security startup check (§6). Local runs set `SPRING_PROFILES_ACTIVE=local`
  in the IDE run configuration; the image in `docker-compose.yml` runs without a profile, set
  by its environment alone, as production is.
- Reactive: R2DBC for the app and JDBC for Liquibase, both from the environment, with every pool
  size set on purpose (§9). Servlet: one JDBC `DataSource` (HikariCP) for the app and Liquibase,
  from the environment, with every pool size set on purpose (§9), and requests on virtual threads.
- Log levels per package from the environment (§7).

```properties
spring.application.name=health-record
spring.r2dbc.url=${DB_R2DBC_URL}
spring.r2dbc.username=${DB_USERNAME}
spring.r2dbc.password=${DB_PASSWORD}
spring.r2dbc.pool.max-size=${DB_POOL_MAX_SIZE:20}
spring.r2dbc.pool.max-acquire-time=${DB_POOL_CONNECTION_TIMEOUT:3000}
spring.r2dbc.pool.validation-depth=${DB_POOL_VALIDATION_DEPTH:remote}
spring.liquibase.url=${DB_JDBC_URL}
spring.liquibase.user=${DB_USERNAME}
spring.liquibase.password=${DB_PASSWORD}
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Servlet:

```properties
spring.application.name=health-record
spring.threads.virtual.enabled=true
spring.datasource.url=${DB_JDBC_URL}
spring.datasource.username=${DB_USERNAME}
spring.datasource.password=${DB_PASSWORD}
spring.datasource.hikari.maximum-pool-size=${DB_POOL_MAX_SIZE:20}
spring.datasource.hikari.connection-timeout=${DB_POOL_CONNECTION_TIMEOUT:3000}
spring.liquibase.change-log=classpath:db/changelog/db.changelog-master.yaml
logging.level.root=INFO
logging.level.com.elioo.healthrecord=${APP_LOG_LEVEL:INFO}
```

Kit: `kit/reactive/src/main/resources/application.properties`,
`kit/servlet/src/main/resources/application.properties`.

### rest.http

Every endpoint gets one hand-run request in `rest.http` at the service root. Locally the token
comes from the mock issuer that `docker compose up` starts (§6):

```http
### Get a token for a local caller (mock-oauth2-server)
# @name token
POST http://localhost:8090/default/token
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials&client_id=user-a&client_secret=any&role=PATIENT

### Record a blood pressure reading
POST http://localhost:8080/api/v2/health-record/patient/vitals
Content-Type: application/json
Authorization: Bearer {{token.response.body.access_token}}
Idempotency-Key: {{$uuid}}
client-request-id: local-{{$uuid}}

{ "type": "PULSE", "value": 72 }
```

### Rules

- **Enforced** Spotless: import order `java`, `javax`, `jakarta`, `org`, `com`, others; no unused imports; no trailing whitespace; final newline; 4-space indent.
- **Enforced** Checkstyle: no `System.out`/`System.err`, no inline fully-qualified project type, lowercase packages, files ≤ 900 lines, methods ≤ 120 lines, ≤ 13 parameters; limits only go down. Only `build/generated/` is excluded.
- **Enforced** [reactive] Checkstyle: no blocking call in main code (`.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`), except `.block()` in an `adapter/in/messaging/*Listener` (§16) and `.block(Duration)` in an `adapter/in/schedule/*Job` (§19).
- **Enforced** ArchUnit `ArchitectureTest` runs in every build.
- **Enforced** JaCoCo floor 70% line / 50% branch in `check`, raised over time.
- **Convention** The Sonar quality gate is waited on in CI (`sonar.qualitygate.wait=true`).
- **Convention** The Dockerfile is the fixed one above: wrapper build, cached dependency layer, Boot layers, `USER 10001`, `MaxRAMPercentage=75`, no secrets, no `HEALTHCHECK`. (decided: D14)
- **Convention** `docker-compose.yml` runs Postgres and mock-oauth2-server locally; the service's image under the `app` profile, without the `local` profile, logging JSON on stdout, with no log volume; and the OpenTelemetry Collector (`otel-collector`, configured by `config/otel/collector.yaml`) and the development backend (`grafana/otel-lgtm`) under the `telemetry` profile, both images pinned to an exact version, the app sending to `OTEL_EXPORTER_OTLP_ENDPOINT` and depending on the Collector with `required: false`. (decided: D4, accepted: P43)
- **Convention** GitHub Actions runs `./gradlew clean check` on every push; on `main`, Sonar, then the image to GHCR tagged with the SHA; one deploy at a time.
- **Convention** Every port a compose file publishes binds `127.0.0.1` (`"127.0.0.1:${APP_PORT:-8080}:8080"`), never every interface: the compose files hold local passwords, and the mock issuer gives any caller a token with any role. `check-skill.sh hygiene` refuses a mapping without the address in the skill's own compose files and Markdown samples.
- **Convention** Secrets and URLs come from environment variables; profiles are `local`, `dev`, `staging`, `prod`.
- **Convention** Every endpoint has a request in `rest.http`.
