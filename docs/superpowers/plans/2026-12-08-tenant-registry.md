# The tenant registry, and the platform pieces that learn tenants (P51, plan 2 of 4) — implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A finished platform service, `platform/tenant-registry`, that creates, suspends and offboards
tenants in resumable recorded steps and publishes them on `platform.tenant.v1`. It comes with the
changes that let the Keycloak overlay, the flags server and the audit service serve many tenants, and
with Keycloak measured at 100 and 300 realms.

**Architecture:**
- **The registry** is `skills/elioo-java-style/platform/tenant-registry/`, a single-module servlet
  service built like `platform/audit`:
  - its own Postgres database, schema `registry`, with an owner (migrate run mode) and a runtime user;
  - an API and a Thymeleaf console, both behind the realm role `platform-admin`;
  - a step engine that runs the provisioning and offboarding processes one step at a time, records
    each step's state, and resumes a failed process from its failed step when retried;
  - a copy of the kit's outbox relay to publish `platform.tenant.v1` and `platform.tenant-command.v1`;
  - listeners on `platform.tenant-migration.v1` and `platform.tenant-command-result.v1`.
- **Identity** goes through the Keycloak overlay, which gains tenant-realm, shared-realm and API-client
  modes. The registry runs `apply-overlay.sh` from its own image, with kcadm copied from the Keycloak
  image. It uses the admin REST API for what the overlay does not own: organizations, users, secrets
  and deletes.
- **The flags server** stores a tenant's override of a route flag as the ff4j property
  `tenant.<slug>.<feature>`, valued `true` or `false` (plan 1's R11). The registry writes and removes
  these through a new token-protected endpoint, and a console page switches them by hand.
- **The audit service** chains each tenant's events in streams of their own (`<slug>/<topic>:<partition>`).
  It removes a tenant's streams whole on the registry's command, recording the heads it removed. It
  exports a tenant with its verification, and scopes its console to the signed-in tenant.

**Tech Stack:** Java 25, Spring Boot 4.1.3 (Spring MVC on virtual threads, Spring Security resource
server and `oauth2Login`, Thymeleaf, Spring JDBC, HikariCP, Liquibase, Spring Kafka), Gradle 9.9.2,
Postgres 17, Keycloak 26.8.2 (admin REST API and kcadm), Kafka 4.2.2, Testcontainers 2.0.5, WireMock,
bash 3.2 and jq for the overlay.

**Stack:** servlet MVC/JDBC on virtual threads, because the audit service and the flags server are
built that way, and the registry's work (JDBC DDL, subprocesses, admin calls) blocks.

**Spec:** `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md` (approved, "T§"). The shared names
are in `docs/superpowers/plans/2026-12-08-tenancy-analytics-contract.md` ("the contract"). Read both
first. This plan's scope is T§5.5, T§5.6, the T§5.7 rows for the Keycloak overlay, flags (P47) and
audit (P46), and T§6a's realm measurement. Plan 1 (`2026-12-08-tenancy-kit.md`) owns the kit, the
`migrate` run mode, the event JSON Schemas and guide §18. This plan consumes them and does none of
plan 1's, 3's or 4's work.

Path shorthands:
- `S` = `skills/elioo-java-style`;
- `P` = `S/platform/tenant-registry`, `J` = `P/src/main/java/com/elioo/tenants`;
- `UT` = `P/src/test/java/com/elioo/tenants`, `IT` = `P/src/integrationTest/java/com/elioo/tenants`;
- `A` = `S/platform/audit`, `AJ` = `A/src/main/java/com/elioo/audit`, `AIT` = `A/src/integrationTest/java/com/elioo/audit`;
- `F` = `S/platform/flags-server`, `FJ` = `F/src/main/java/com/elioo/flags`, `FIT` = `F/src/integrationTest/java/com/elioo/flags/integration`;
- `K` = `S/platform/keycloak`, `KF` = `S/platform/kafka/strimzi`.

## Global Constraints

**Branch and scope**
- Work on `feat/tenant-registry` in the worktree `../hjss-worktrees/tenant-registry`. Cut it from
  `feat/tenancy-analytics` after plan 1's Task 1 has landed the event schemas. Task 17 merges it back
  into `feat/tenancy-analytics`. Never push. Every commit ends with
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Files this plan may change:
  - `P/**`, `A/**`, `F/**`, `K/**`, `S/platform/kafka/**`;
  - `scripts/build-tenant-registry.sh`, `scripts/measure-keycloak-realms.sh`,
    `scripts/build-keycloak-overlay.sh`, `scripts/build-audit.sh`, `scripts/build-flags-server.sh`;
  - the `platform` part of `scripts/check-skill.sh`;
  - `tests/tenant-registry/**`, `tests/keycloak/**`;
  - in `S/guide/18-*.md`, the subsections "The tenant registry" and "How many realms" only.
- No kit file changes (`S/kit/**` is plan 1's). No gateway change (plan 3's). No `decisions.md` change
  (P51 is plan 1's).
- Never open anything under `tests/behaviour/`.
- No employer, company, client or office product name in any file (`check-skill.sh names`).
- **Disk.** Before every step that runs Docker (Testcontainers, compose or an image build), check
  `df -Pk . | awk 'NR==2{print int($4/1048576)}'` is at least `5`. Under 5 GB free, the controller
  stops and reports; it never deletes anything to make room.

**Versions**
- Java 25, Spring Boot 4.1.3, Gradle 9.9.2, as the kit.
- Images:
  - `postgres:17-alpine` (Testcontainers included);
  - `quay.io/keycloak/keycloak:26.8.2`;
  - `apache/kafka:4.2.2` (the one tag `check-skill.sh` enforces);
  - `eclipse-temurin:25-jre`.
- Testcontainers 2.0.5. JSON Schema validation uses the library and version that plan 1 Task 1 adds to
  the kit's catalog. The registry's catalog is a superset of the kit's (checked).

**Contract names, verbatim**
- Topics:
  - `platform.tenant.v1`: compacted, key = slug, value exactly the contract's JSON;
  - `platform.tenant-migration.v1`: key `<slug>:<service>`;
  - `platform.tenant-command.v1` and `platform.tenant-command-result.v1` (R4; schemas from plan 1 Task 1).
- Fields:
  - `status` is one of `provisioning|active|suspended|offboarding|removed`;
  - `modes` are `realm|organization|api-client`;
  - claims `tenant_id` and `tenant_mode`.
- Slug `[a-z][a-z0-9-]{1,30}`.
- Database names:
  - schema `t_<slug>` (`-` → `_`);
  - roles `t_<slug>__<context>_rw|_ro`;
  - logins `app_<service>`, `migrator_<service>`;
  - roles `tenant_owner`, `tenant_provisioner`;
  - schemas `ref`, `platform`, `no_tenant`.
- Roles: `platform-admin`, `auditor` (per tenant), `platform-auditor` (across tenants).
- Kafka header `tenant-id`.

**Backward compatibility (binding)**
- The audit service:
  - with `elioo.audit.tenancy.enabled=false` (the default) and records without a `tenant-id` header,
    it stores, chains, verifies, searches and exports exactly as today;
  - every existing unit and integration test passes unchanged, and none is deleted.
- The flags server: with no `FLAGS_TENANT_TOKENS`, it behaves as today and its existing tests pass
  unchanged.
- The Keycloak overlay:
  - with `TENANCY` unset, every existing harness step in `build-keycloak-overlay.sh` passes unchanged;
  - a second run still prints `overlay: 0 changes`.

**Security**
- The registry is internal network only: a NetworkPolicy and an internal ingress, as for the audit
  service.
- Every `/api/**` and console path needs `ROLE_PLATFORM-ADMIN`, from `realm_access.roles` in the
  platform realm. Only `/actuator/health` is open.
- **Secrets.** No secret, password, client secret or admin token in a log line, a history row, an
  exception message, a step error, a Kafka message or the overlay env file the registry renders.
  - The registry never stores a tenant credential. Issuing one rotates it in Keycloak and returns it
    once.
  - k8s variables named `*PASSWORD*|*SECRET*|*KEY*|*TOKEN*` use `secretKeyRef`.

**Verification (each task names what it runs)**
- `bash scripts/check-skill.sh all`: every part prints `ok`.
- `bash scripts/build-tenant-registry.sh` (Task 1), `--up` and `--image [TAG]` (Task 15). Success
  prints `ok   tenant-registry build (unit tests <n>, integration tests <m>, Checkstyle checked <k> files)`.
- `bash scripts/build-audit.sh`, `bash scripts/build-flags-server.sh`,
  `bash scripts/build-keycloak-overlay.sh`.
  - Report the test counts before and after each task that touches these projects. A task never loses
    a test.
- For a fast loop, run `cd build/tenant-registry && ./gradlew integrationTest --tests '<Class>'` after
  one script run. Always edit the source under `P`, and rerun the script before committing.

## Review Focus

1. **Two tenants claim one host**, including the same host in another letter case or with a trailing
   dot. This should be 409 `CONFLICT` naming the host, with nothing written, never a 500 from the
   unique index (Task 2: `hostClaimedTwiceIs409InAnyCase`).
2. **A slug or context whose derived Postgres names collide or overflow.** Examples: `a--b`, a slug
   ending in `-`, or a 31-character slug with a long context name that makes a role name longer than
   63 bytes. This should be 400 at creation, or a refused start for a bad context name. Postgres must
   never silently truncate an identifier (Task 2: `slugRules`; Task 1: `contextNameTooLongForARoleRefused`).
3. **The registry dies in the middle of a step**, for example after Keycloak created the realm but
   before the step row was marked done. The re-run should find what exists and finish, never fail
   with "realm exists" (Task 7: `identityStepIsIdempotentAfterACrash`; Task 5:
   `databaseStepRunsTwice`).
4. **A late, duplicate or earlier-attempt migration report.** It counts only when it is newer than the
   current attempt. A repeated success never reactivates a suspended tenant (Task 8:
   `reportFromAnEarlierAttemptIsIgnored`, `duplicateSuccessDoesNotResumeASuspendedTenant`).
5. **Override properties meet the rest of the flags server.** Three cases:
   - a service named `tenant` registers switches `tenant.x`;
   - the stale page lists every override as "never registered";
   - an override name `tenant.<slug>.<feature>` is longer than ff4j's 100-character property column.

   Overrides should never collide with switches, never appear as stale, and an over-long name should
   be 400 naming the flag, never a 500 (Task 9: `serviceNamedTenantRefused`,
   `overridesAreNotStale`, `overrideNameOver100CharactersIs400`).

## Rulings (choices the spec leaves open, T§7 and others)

- **R1 Event value.** The value on `platform.tenant.v1` is the contract's JSON itself, not wrapped in
  P50's five-field envelope.
  - Headers: CloudEvents (`ce_type=platform.tenant.<status>`, `ce_source=/tenant-registry`) plus
    `tenant-id=<slug>`.
  - It is published through a copy of the kit's outbox (`OutboxWriter.writeEvents`) in the same
    transaction as the record change. A removed tenant is never tombstoned: the record stays as proof.
- **R2 First publication.** A tenant is first published by the `migrate` step, after its identity and
  schemas exist, and not when it is created. Each attempt of `migrate` republishes it, which is how a
  migrator is asked again.
- **R3 Reports.** A migration report counts toward a provisioning attempt only when its `at` is on or
  after that attempt's start.
  - A `failed` report fails the `migrate` step of a provisioning tenant.
  - It suspends an `active` tenant, with the reason `migration failed: <service>/<context>`.
  - Nothing resumes a tenant automatically.
  - An unreadable report is logged as one WARN (topic, partition, offset) and counted
    (`registry.reports.invalid`), then skipped. There is no dead-letter topic.
- **R4 Export and removal protocol.** Two new topics carry it:
  - `platform.tenant-command.v1`: key slug, value
    `{"commandId":"<uuidv7>","tenantId","kind":"export"|"remove-audit","at"}`;
  - `platform.tenant-command-result.v1`: key `<slug>:<service>`, value
    `{"commandId","tenantId","kind","service","context","status":"succeeded"|"failed","location","sha256","bytes","error","at"}`.
  - Both are delete, 7 days, 6 partitions. Each attempt of a step sends a new `commandId`.
  - `export` is answered by every service holding the tenant (its migrator in `watch` mode, plan 1)
    and by the audit service. `remove-audit` is answered by the audit service only. Other services
    ignore a kind they do not handle.
- **R5 Export format and place.** One system-wide destination, `s3://bucket/prefix` or `file:/dir`
  (`ELIOO_EXPORT_DESTINATION`; the audit service reads `AUDIT_TENANT_EXPORT_DESTINATION`).
  - Object: `<destination>/<slug>/<commandId>/<service>-<context>.zip`.
  - The zip holds `manifest.json` (`{"tenantId","service","context","commandId","createdAt","files":[{"name","rows","sha256"}]}`)
    and one `<table>.csv` per tenant table (`COPY … TO STDOUT WITH (FORMAT csv, HEADER)`, as
    `migrator_<service>`).
  - `ref` and `platform` rows are not exported.
  - The audit service's zip is `audit-audit.zip` with `audit-events.csv`, `activity-records.csv`,
    `verification.json` and `manifest.json`.
- **R6 Hand-over and timing.** The registry hands over an export by listing each result's location,
  size and sha256 on the console. A `platform-admin` confirms the hand-over, and who and when are
  recorded.
  - Removal is due at `offboardingStartedAt + max(graceDays, dataRetentionDays)` days, and never
    before the hand-over when `exportRequired`.
  - `auditRetention` is `with-data`, or an ISO-8601 period such as `P2Y`, counted from `removedAt`.
    With a period, a removed tenant's streams stay, readable only by `platform-auditor`.
- **R7 Audit streams.** A record whose `tenant-id` header is present gets stream
  `<slug>/<topic>:<partition>` and `tenant_id = <slug>`.
  - With no header, it gets today's stream and a null `tenant_id`.
  - An invalid header value is an invalid record (quarantine).
  - The removal is the SECURITY DEFINER function `audit.remove_tenant_streams(text, uuid)`, owned by
    the owner and executable by the runtime user.
  - The Kafka ACL vouches that only the registry writes `platform.tenant-command.v1`, as each
    service's ACL vouches for its audit topic.
- **R8 Audit console scope.** In tenancy mode, the console's tenant is the ID token's `tenant_id`.
  - A tenant-realm auditor signs in on registration `tenant-<slug>` (issuer `<base>t-<slug>`, the
    same client id and secret in every tenant realm).
  - `platform-auditor` picks one tenant at a time, or `-` for rows with no tenant.
  - `auditor` without a `tenant_id` sees rows with no tenant only.
- **R9 Identity names.**
  - Realm `t-<slug>`.
  - Organization alias = slug, with one unverified domain `<slug>.<organization-domain-suffix>`
    (default `tenants.internal`).
  - API client `api-<slug>`: in the tenant's own realm when `realm` is among its modes, else in the
    shared realm.
  - The gateway and audit-console clients in every tenant realm get the system's one shared secret,
    set by the registry.
  - `realm` and `organization` exclude each other in one tenant (a person belongs to one identity);
    either may go with `api-client`.
- **R10 Where `tenant_mode` comes from.**
  - In a tenant realm: the realm default scope `<SYSTEM_AUDIENCE>-tenant` maps `tenant_id`, and each
    client the overlay manages carries a hardcoded `tenant_mode=realm`.
  - In the shared realm: the built-in client scope `organization` carries the membership mapper
    (claim `tenant_id`, single-valued) and `tenant_mode=organization`.
  - On an API client: client mappers `tenant_id=<slug>` and `tenant_mode=api-client`.
- **R11 Database boundary.**
  - The registry, as `tenant_provisioner`, creates in each context database the schema (owner
    `tenant_owner`), the two roles, `USAGE` on the schema, the default privileges for `tenant_owner`
    in it, and the memberships `app_<service>` `WITH INHERIT FALSE, SET TRUE`.
  - It also grants `ref_reader` and `tenant_platform` (plan 1's bootstrap roles) to both tenant roles,
    which inherit. These are exactly the statements of plan 1's reference
    `S/kit/common/tenancy/src/test/resources/tenancy/provision-tenant.sql`.
  - One database alias holds at most one context of a tenant.
- **R12 Engine.** One replica (`Recreate`). Steps are never retried automatically. A `waiting` step is
  polled every `step-poll` (5 s). A failed step waits for `POST /api/tenants/{id}/retry`.
- **R13 Registry's own trail.** The registry's actions go to its append-only `registry.tenant_history`
  table, shown per tenant, not to an audit topic.
- **R14 Offboarding in organization mode.** It deletes the organization, and then every former member
  who belongs to no other organization, because a person belongs to the tenant (T§3).
- **R15 Realm ceiling.** The ceiling is the largest measured realm count with:
  - Keycloak start-up ≤ 120 s;
  - container memory ≤ 2 GiB;
  - one tenant's identity provisioning ≤ 120 s.

  If 300 passes, the guide states 300 as measured and nothing beyond it.

## Interfaces other plans consume

| # | Consumer | Interface |
|---|---|---|
| I1 | plan 1 (migrator `watch`) | The registry publishes a tenant with `status:"provisioning"` only after its schemas and roles exist, and republishes it on every retry. The migrator migrates on every `provisioning` record it reads, including a republished one, and reports one message per (tenant, service, context) on `platform.tenant-migration.v1`. It ignores `removed`. |
| I2 | plan 1 (database bootstrap) | The registry runs plan 1's `provision-tenant.sql` statements in code (R11). It needs `tenant_owner`, `ref_reader` and `tenant_platform` from plan 1's `bootstrap.sql` in every context database. A change to that reference SQL is a change to `DatabaseProvisioner`. |
| I3 | plan 1 Task 17 (every service) | **Export run mode.** One-shot: `java -jar app.jar --elioo.export=<slug> [--elioo.export.out=<file:/…|s3://…>]` writes R5's zip for each context the service holds the tenant on, then exits 0, 1 (failed) or 2 (usage). In `--elioo.migrate=watch`, the same code answers `kind:"export"` commands from `platform.tenant-command.v1` into `ELIOO_EXPORT_DESTINATION` and reports on `platform.tenant-command-result.v1` with `service`, `context`, `location`, `sha256` (hex, of the zip), `bytes` and `status`. |
| I4 | plan 1 (kit flags client) | As plan 1's R11: a `PropertyString` named `tenant.<slug>.<feature>`, value `true` or `false`, fixed values `{false, true}`, served by `GET /ff4j/propertyStore/properties`. The flags server writes it (Task 9). |
| I5 | plan 1 (database bootstrap, demos) | Plan 1's `bootstrap.sql` creates `tenant_owner`, `ref_reader`, `tenant_platform`, `no_tenant`, `ref`, `platform`, `app_<service>` and `migrator_<service>`. This plan ships `P/docker/context-db-bootstrap.sql`, run after it, which creates `tenant_provisioner` (`LOGIN CREATEROLE`, `CREATE` on the database), grants it `tenant_owner` `WITH INHERIT TRUE, SET TRUE`, and grants it `ref_reader` and `tenant_platform` `WITH ADMIN TRUE, INHERIT FALSE, SET FALSE`. |
| I6 | plan 1 (JSON Schema) | `offboarding.auditRetention` matches `^(with-data\|P(\d+Y)?(\d+M)?(\d+D)?)$`. `identity.realm` is `t-<slug>` or null, `identity.organizationId` is Keycloak's id or null, and `identity.clientIds` is `["api-<slug>"]` or `[]`. |
| I7 | plan 1 (guide §17 text) | Tenant audit streams are named `<slug>/<topic>:<partition>`. A removal is recorded in `audit.tenant_removal` and as a `TENANT_STREAMS_REMOVED` row in the `console` stream. |
| I8 | plan 3 (gateway) | Realm issuer `<kc>/realms/t-<slug>`. The gateway client has the same id and the one shared secret in every tenant realm, with, for each of the tenant's hosts, the redirect URI `<origin>/login/oauth2/code/tenant-<slug>` and the post-logout URI `<origin>/` (`<origin>` from `keycloak.gateway-origin`, Task 7). Introspection answers carry `tenant_id`, `tenant_mode` and, in the shared realm, `organization` (an object of alias → `{"id"}`) (Task 6). API client id `api-<slug>`, client credentials only. Organization alias = slug. Hosts are in the tenant record, with `<slug>.<base-domain>` always first for `realm` tenants. The gateway's activity records carry the `tenant-id` header, which the audit service stores as the record's `tenant_id` (Task 11). `build-tenant-registry.sh --image [TAG]` (Task 15); the API calls create, `GET /api/tenants/{id}` (`data.status`), suspend and offboard, and `REGISTRY_STEP_POLL`, all in the README (Task 15). |
| I9 | plans 1 and 3 (Kafka users) | Every tenancy service's `KafkaUser` needs Read on `platform.tenant.v1` and `platform.tenant-command.v1`, and Write on `platform.tenant-migration.v1` and `platform.tenant-command-result.v1`. This plan adds the `tenant-registry` user and the audit user's rights only. |

---

## File structure

```
P/  settings.gradle build.gradle gradle/{libs.versions.toml,integration-test-suite.gradle,spotless.gradle,wrapper/…}
    config/checkstyle/checkstyle.xml  kit-files.txt  kit-values.env  Dockerfile  .dockerignore  compose.yml
    compose/{init-users.sql}  docker/{context-db-bootstrap.sql}  overlay/{apply-overlay.sh,overlay-lib.sh} (byte copies of K)
    k8s/{deployment,service,ingress-internal,networkpolicy,migrate-job,configmap}.yaml  README.md  GO-LIVE.md
  J/ TenantRegistryApplication, RunMode
     core/**                      kit copies (kit-files.txt), incl. core/messaging outbox relay
     config/   RegistryProperties, SecurityConfig, KafkaConfig
     tenant/   Tenant, TenantMode, TenantStatus, Identity, Placement, OffboardingPolicy, AuditRetention, Limits,
               Slug, NewTenantRequest, TenantChange, TenantStore, TenantHistory, TenantEvents, TenantJson
     lifecycle/ LifecycleStep, StepResult, StepRun, StepState, Process, StepStore, LifecycleRunner, StepFailedException,
               Processes (the two step lists), MigrateStep, ActivateStep, ExportStep, HandoverStep, GraceStep,
               MarkRemovedStep, AuditRemovalStep
     database/ ContextDatabases, DatabaseProvisioner, DatabaseStep, DropDatabaseStep
     identity/ OverlayRunner, OverlayRequest, OverlayResult, KeycloakAdmin, IdentityStep, SeedAdminStep,
               DeleteIdentityStep, Credentials
     flags/    FlagsClient, SeedFlagsStep, DeleteFlagsStep
     messaging/ MigrationReport, MigrationReportListener, TenantCommand, TenantCommands, CommandResult, CommandResultListener
     api/      TenantController, TenantView, TenantDetail, LifecycleController
     console/  ConsoleController, RealmRolesMapper, KeycloakRegistrations; templates/{layout,tenants,tenant,new}.html
  src/main/resources/ application.properties, application-owner.properties, logback-spring.xml, db/changelog/*
scripts/build-tenant-registry.sh   scripts/measure-keycloak-realms.sh
tests/tenant-registry/up.sh        tests/keycloak/{scale.compose.yml,realm-template.jq}
```

---

### Task 1: The registry's skeleton, schema, run modes, build script and check

**Files:**
- Create the build files:
  - `P/settings.gradle` (`rootProject.name = 'tenant-registry'`);
  - `P/build.gradle`: the audit service's `build.gradle` dependencies minus `awssdk-s3` and caffeine,
    plus `spring-boot-starter-oauth2-resource-server`. `bootJar.archiveFileName = 'tenant-registry.jar'`.
    JaCoCo floors are 0.70 line and 0.50 branch;
  - `P/gradle/libs.versions.toml`: the kit's catalog plus the JSON Schema validator line (plan 1's);
  - `P/gradle/integration-test-suite.gradle`, `P/gradle/spotless.gradle`,
    `P/gradle/wrapper/gradle-wrapper.properties`, `P/config/checkstyle/checkstyle.xml`: copies of the
    audit service's.
- Create `P/kit-values.env`: `root=com.elioo.tenants`, `rootPath=com/elioo/tenants`,
  `service=tenant-registry`, `Application=TenantRegistryApplication`, `schema=registry`.
- Create `P/kit-files.txt`, in the gateway's format, with these kit paths:
  - common: `core/config/{ClockConfig,LoggingConfig}`, `core/filters/{HeaderNames,MDCKeys,RequestLogProperties,TraceIds}`,
    `core/response/*`, `core/util/{Ids,PiiMasker}`, `core/util/exception/*`;
  - servlet: `core/adapter/in/web/{GlobalExceptionHandler,LastResortErrorHandler}`, `core/filters/IWebFilter`,
    `core/security/SecurityErrorWriter`;
  - common/messaging: `core/messaging/{OutboxEvent,OutboxRow,OutboxMetrics,RoundResult,TraceContextCodec,MessagingProperties,TransientFailures,CloudEventHeaders,TopicName}`;
  - servlet/messaging: `core/messaging/{OutboxWriter,OutboxStore,OutboxRelay,RelayLock}`;
  - `common/messaging/src/main/resources/db/changelog/create-outbox-event-table.sql`.

  Each copy lives at its path minus the layer prefix, rendered with `kit-values.env`. Add whatever
  file the copied classes need to compile, and list it. `ErrorCode.java` is copied unchanged.
- Create `J/TenantRegistryApplication.java`, `J/RunMode.java` (`SERVICE`, `MIGRATE`), `J/config/RegistryProperties.java`.
- Create the resources:
  - `application.properties`: datasource `REGISTRY_DB_*`; `spring.liquibase.enabled=false`;
    Hikari `maximum-pool-size=10`, `connection-timeout=3000`, `socketTimeout=60`, each with its reason;
    `elioo.tenant-registry.step-poll=${REGISTRY_STEP_POLL:5s}` (the engine's sweep, which a smoke shortens);
    `spring.config.import=optional:file:${REGISTRY_CONFIG:/config/tenant-registry.yaml}`.
  - `application-owner.properties` (Liquibase on, as `REGISTRY_DB_MIGRATION_*`).
  - `logback-spring.xml` (the audit service's).
- Create the changesets in `P/src/main/resources/db/changelog/` (each with `COMMENT ON`, `CHECK`s and
  `--rollback`):
  - `create-registry-schema.sql`;
  - `create-tenant-table.sql`:
    - `id text PK CHECK (id ~ '^[a-z][a-z0-9-]{1,30}$')`, `name`, `modes text[]`, `realm`,
      `organization_id`, `client_ids text[]`, `placements jsonb`;
    - `status CHECK IN (5 values)`, `status_reason`, `plan`;
    - `export_required`, `grace_days`, `data_retention_days`, `audit_retention`,
      `requests_per_second`, `first_admin jsonb`, `api_client jsonb`;
    - `created_at`, `updated_at`, `offboarding_started_at`, `handed_over_at`, `handed_over_by`,
      `removed_at`, `version bigint`.
  - `create-tenant-host-table.sql`: `host text PK`, `tenant_id` FK, `position int`.
  - `create-tenant-step-table.sql`: PK `(tenant_id, process, step)`, `position`,
    `state CHECK IN ('pending','running','waiting','done','failed','skipped')`, `attempt`,
    `attempt_started_at`, `finished_at`, `waiting_until`, `waiting_reason`, `error`, `detail jsonb`.
  - `create-migration-report-table.sql`: PK `(tenant_id, service, context)`, `status`, `error`,
    `reported_at`, `received_at`.
  - `create-command-result-table.sql`: PK `(command_id, service, context)`, `tenant_id`, `kind`,
    `status`, `location`, `sha256`, `bytes`, `error`, `reported_at`.
  - `create-tenant-history-table.sql`: `id uuid PK`, `tenant_id`, `at`, `actor`, `action`, `detail jsonb`.
  - the outbox copy;
  - `grant-runtime-user.sql`:
    - `SELECT, INSERT, UPDATE` on tenant, tenant_step, migration_report, command_result and the outbox;
    - `SELECT, INSERT, DELETE` on tenant_host;
    - `INSERT, SELECT` only on tenant_history.
- Create `P/compose/init-users.sql` (`registry_owner`, `registry_app`; local passwords) and
  `P/docker/context-db-bootstrap.sql` (I5).
- Create `scripts/build-tenant-registry.sh`, a copy of `build-audit.sh`'s build mode with `SRC=$P`,
  `OUT=build/tenant-registry` and `LOGS=build/tenant-registry-logs`. It also:
  - copies plan 1's schema folder `S/kit/common/tenancy/src/test/resources/tenancy/` into
    `$OUT/src/integrationTest/resources/tenancy/`, and fails `FAIL tenant-registry: no tenancy schemas`
    when it is missing;
  - checks `jq` and `bash` (the overlay runs in the integration tests).
- Modify `scripts/check-skill.sh`. Add `check_platform_tenant_registry` to `check_platform`:
  - kit drift: render each `kit-files.txt` entry with `kit-values.env` and diff it with the copy, as
    `check_platform_gateway` does;
  - `P/overlay/apply-overlay.sh` and `overlay-lib.sh` are `cmp`-equal to `K`'s;
  - the catalog is a superset of the kit's;
  - the k8s rules of `check_platform_audit` (Task 15 adds the files): `replicas: 1`, `Recreate`, no
    `REGISTRY_DB_MIGRATION` in the deployment, secrets by reference.
- Tests:
  - `UT/config/RegistryPropertiesTest`, `UT/RunModeTest`;
  - `IT/support/RegistryDatabase` (Testcontainers Postgres 17, database `registry`, init
    `compose/init-users.sql`; runs the migrate mode as the owner once);
  - `IT/SchemaIntegrationTest`.

**Interfaces (Produces):**

```java
@ConfigurationProperties("elioo.tenant-registry") @Validated
public record RegistryProperties(@NotNull Map<String, Database> databases, @NotNull Map<String, Context> contexts,
        @NotBlank String baseDomain, @Valid @NotNull Keycloak keycloak, @Valid @NotNull Flags flags,
        @Valid @NotNull Audit audit, @Min(1) int defaultRequestsPerSecond,       // 50
        @NotNull Duration migrationTimeout, @NotNull Duration exportTimeout,        // 15m, 6h
        @NotNull Duration stepPoll) {                                               // 5s
    // compact ctor: context names ^[a-z][a-z0-9_]{0,24}$, plan 1's elioo.tenancy.context rule (so "t_" + 31 + "__" + context + "_rw" <= 63 bytes);
    // each context's defaultDatabase is a key of databases; services non-empty, each ^[a-z][a-z0-9-]{0,62}$
    public record Database(@NotBlank String url, @NotBlank String username, String password) {}   // tenant_provisioner; toString masks
    public record Context(@NotBlank String defaultDatabase, @NotEmpty List<String> services) {}
    public record Keycloak(@NotBlank String url, @NotBlank String adminRealm, @NotBlank String adminUser, String adminPassword,
            @NotBlank String sharedRealm, @NotBlank String realmPrefix /* "t-" */, @NotBlank String organizationDomainSuffix,
            @NotBlank String overlayEnv, @NotBlank String overlayDir, @NotBlank String kcadm,
            String gatewayClientSecret, String auditConsoleClientSecret, @NotBlank String firstAdminRole /* "admin" */,
            @NotEmpty List<String> apiClientRoles /* the overlay's API_CLIENT_ROLES, e.g. "doctor" */,
            @NotBlank String gatewayOrigin /* "https://{host}"; the demo "http://{host}:8080" */) {}
    public record Flags(String url, String token, @NotNull Map<String, Boolean> defaults) { public boolean enabled(); }  // url blank = off; defaults: feature uid -> value
    public record Audit(boolean enabled) {}
}
public enum RunMode { SERVICE, MIGRATE; public static RunMode from(String[] args); }  // --elioo.tenant-registry.migrate; near-miss refused as in audit's RunMode
```

- [ ] **Step 1: Write the failing tests.**
  - `RegistryPropertiesTest`:
    - `contextNameTooLongForARoleRefused`: a 26-character context name is refused (Review Focus 2);
    - `contextWithUnknownDatabaseRefused`;
    - `contextWithoutServicesRefused`;
    - `toStringMasksEveryPasswordSecretAndToken`.
  - `RunModeTest`: `noFlagIsService`, `migrateFlag`, `nearMissRefused` (`--elioo.tenant-registry.migrate=true`).
  - `SchemaIntegrationTest`:
    - `migrateCreatesTheRegistryTables`: exactly tenant, tenant_host, tenant_step,
      migration_report, command_result, tenant_history and outbox_event, plus Liquibase's two;
    - `runtimeUserCannotUpdateOrDeleteHistory`: SQLState `42501`;
    - `runtimeUserCannotChangeTheSchema`;
    - `statusCheckRefusesAnUnknownStatus`;
    - `slugCheckRefusesABadId`.
- [ ] **Step 2:** Write the build script and run `bash scripts/build-tenant-registry.sh`. Expected:
  `FAIL tenant-registry: build failed`.
- [ ] **Step 3:** Implement the files above.
- [ ] **Step 4:** Run `bash scripts/build-tenant-registry.sh`, then `bash scripts/check-skill.sh platform`.
  Expected: `ok   tenant-registry build (…)` and `ok   platform`.
- [ ] **Step 5:** Commit `feat(tenant-registry): skeleton, schema, migrate run mode, build script and check`.

### Task 2: The tenant record, its rules and its event (T§5.5)

**Files:**
- Create in `J/tenant/`: `Tenant`, `TenantMode`, `TenantStatus`, `Identity`, `Placement`,
  `OffboardingPolicy`, `AuditRetention`, `Limits`, `Slug`, `NewTenantRequest`, `TenantStore`,
  `TenantHistory`, `TenantJson`, `TenantEvents`.
- Create in `S/platform/kafka/strimzi/`:
  - `topics/platform.tenant.v1.yaml` (the compacted data-topic rule);
  - `topics/platform.tenant-migration.v1.yaml`, `topics/platform.tenant-command.v1.yaml`,
    `topics/platform.tenant-command-result.v1.yaml` (delete, `retention.ms: 604800000`, 6 partitions,
    3 replicas, `min.insync.replicas: 2`);
  - `users/tenant-registry.yaml`:
    - Write and Describe on `platform.tenant.v1` and `platform.tenant-command.v1`;
    - Read and Describe on `platform.tenant-migration.v1` and `platform.tenant-command-result.v1`;
    - group `tenant-registry`, Read;
  - list all five in `kustomization.yaml`.
- Tests: `UT/tenant/SlugTest`, `UT/tenant/NewTenantRequestTest`, `UT/tenant/TenantJsonTest`,
  `IT/tenant/TenantStoreIntegrationTest`, `IT/tenant/TenantEventsIntegrationTest` (Kafka container).

**Interfaces (Produces):**

```java
public enum TenantMode { REALM("realm"), ORGANIZATION("organization"), API_CLIENT("api-client"); public String json(); public static TenantMode of(String); }
public enum TenantStatus { PROVISIONING, ACTIVE, SUSPENDED, OFFBOARDING, REMOVED;
    public String json();  public boolean canMoveTo(TenantStatus next); }
    // provisioning->active|offboarding; active->suspended|offboarding; suspended->active|offboarding; offboarding->removed
public record Identity(String realm, String organizationId, List<String> clientIds) {}
public record Placement(String database, String schema) {}
public record AuditRetention(Period period) { public static AuditRetention parse(String); public boolean withData(); public String json(); }
public record OffboardingPolicy(boolean exportRequired, int graceDays, int dataRetentionDays, AuditRetention auditRetention) {
    public static OffboardingPolicy defaults();  // true, 90, 0, with-data
    public Instant removalDue(Instant offboardingStartedAt); }  // + max(graceDays, dataRetentionDays) days
public record Limits(int requestsPerSecond) {}
public record Tenant(String id, String name, Set<TenantMode> modes, Identity identity, List<String> hosts,
        Map<String, Placement> placements, TenantStatus status, String statusReason, String plan,
        OffboardingPolicy offboarding, Limits limits, FirstAdmin firstAdmin, ApiClient apiClient,
        Instant createdAt, Instant updatedAt, Instant offboardingStartedAt, Instant handedOverAt, Instant removedAt, long version) {
    public record FirstAdmin(String username, String email) {}
    public record ApiClient(String auth /* client-secret | private-key-jwt */, String jwksUrl) {} }
public final class Slug {
    public static final Pattern PATTERN;                 // ^[a-z][a-z0-9-]{1,30}$, no "--", not ending in "-"
    public static String schema(String slug);            // "t_" + slug.replace('-', '_')
    public static String role(String slug, String context, boolean readOnly);   // t_<s>__<context>_rw|_ro
    public static String realm(String prefix, String slug);  public static String apiClientId(String slug); }  // "api-"+slug
public record NewTenantRequest(String id, String name, List<String> modes, List<String> hosts, Map<String, String> placements,
        String plan, Offboarding offboarding, Integer requestsPerSecond, Tenant.FirstAdmin firstAdmin, Tenant.ApiClient apiClient) {
    public record Offboarding(Boolean exportRequired, Integer graceDays, Integer dataRetentionDays, String auditRetention) {}
    public List<String> violations(RegistryProperties settings);   // "field: rule", never a value
    public Tenant toTenant(RegistryProperties settings, Clock clock); }  // status PROVISIONING, version 0
public class TenantStore {   // JdbcClient; every write bumps version and updated_at
    public void insert(Tenant tenant);                    // hosts into tenant_host; duplicate host -> AppException(CONFLICT, "hosts: <host> belongs to another tenant")
    public Optional<Tenant> find(String id);  public Tenant get(String id);  // get: NOT_FOUND
    public List<Tenant> list(TenantStatus statusOrNull);
    public Tenant update(String id, UnaryOperator<Tenant> change);       // SELECT … FOR UPDATE, then write
}
public class TenantHistory { public void record(String tenantId, String actor, String action, Map<String, Object> detail); public List<HistoryRow> of(String tenantId); }
public final class TenantJson { public static String event(Tenant t, JsonMapper m); }   // the contract's value, field order as the contract
public class TenantEvents {   // writes through the copied OutboxWriter, in the caller's transaction
    public static final String TOPIC = "platform.tenant.v1";
    public void published(Tenant tenant);   // key = id; headers ce_* + tenant-id
}
```

`NewTenantRequest` rules. Each failure is one violation:
- `id` matches `Slug.PATTERN`. `name` is 1–200 characters.
- `modes`: non-empty, distinct, each a known mode, never both `realm` and `organization` (R9).
- `hosts`: lower-case RFC 1123 names, at most 253 characters, no trailing dot; only with `realm`.
  `<id>.<baseDomain>` is always added first.
- `placements`: keys are known contexts, values are known database aliases, and no alias is used
  twice (R11). A missing context takes its `defaultDatabase`.
- `firstAdmin` is required with `realm` or `organization`, and refused otherwise. `username` matches
  `^[a-z0-9._@-]{3,100}$`, and `email` is an address.
- `apiClient` is only with `api-client` (default `client-secret`). `private-key-jwt` needs an
  `https://` `jwksUrl`.
- `offboarding`: `graceDays` and `dataRetentionDays` are 0–3650; `auditRetention` parses (I6).
- `requestsPerSecond` is 1–100000; default `defaultRequestsPerSecond`.

- [ ] **Step 1: Write the failing tests.**
  - `SlugTest`:
    - `slugRules`: `acme` and `a1-b` pass; `a`, `1a`, `Acme`, `a--b`, `acme-`, and 32 characters
      fail (Review Focus 2);
    - `schemaAndRoleNames`: `st-marys` gives `t_st_marys` and `t_st_marys__clinic_rw`.
  - `NewTenantRequestTest`, one test per rule above, plus:
    - `realmAndOrganizationTogetherRefused`;
    - `twoContextsOnOneDatabaseRefused`;
    - `defaultHostComesFirst`;
    - `violationsNeverEchoValues`.
  - `TenantJsonTest`:
    - `eventMatchesTheContractSchema`: valid against `tenancy/platform.tenant.v1.schema.json`
      (`additionalProperties: false` everywhere, plan 1's R17), for a provisioning, an active and a
      removed tenant;
    - `eventHasExactlyTheContractFields`: the keys equal the contract's list, and
      `offboarding.auditRetention` is `"with-data"` or `"P2Y"`.
  - `TenantStoreIntegrationTest`:
    - `insertAndReadBack`;
    - `hostClaimedTwiceIs409InAnyCase`: `Acme.example.org.` after `acme.example.org` (Review Focus 1);
    - `updateBumpsVersion`;
    - `historyIsAppendOnly`.
  - `TenantEventsIntegrationTest` (registry Postgres and Kafka, relay on):
    - `publishedRecordReachesTheTopicKeyedBySlug`: with the `tenant-id` header and the
      `ce_source=/tenant-registry` header;
    - `rollbackPublishesNothing`.
- [ ] **Step 2:** Run `bash scripts/build-tenant-registry.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement. The normalizing of a host (lower case, no trailing dot) happens before
  validation and storage.
- [ ] **Step 4:** Run the build script and `bash scripts/check-skill.sh platform`. Expected: `ok` for both.
- [ ] **Step 5:** Commit `feat(tenant-registry): tenant record, rules, store and platform.tenant.v1 event`.

### Task 3: The API, its security and the status changes (T§5.5, T§5.6 suspension)

**Files:**
- Create:
  - `J/api/TenantController`, `TenantView`, `TenantDetail`, `LifecycleController`;
  - `J/config/SecurityConfig` (two chains);
  - `J/console/RealmRolesMapper` (the audit service's, adapted);
  - `J/tenant/TenantChange`: the status changes, each publishing and writing history.
- Tests: `UT/tenant/TenantStatusTest`, `IT/api/TenantApiIntegrationTest`, `IT/api/SecurityIntegrationTest`.

**Interfaces (Produces):**

```java
// /api/** : oauth2ResourceServer(jwt), issuer REGISTRY_JWT_ISSUER_URI, authorities from realm_access.roles -> ROLE_<UPPER>;
// every path hasRole("PLATFORM-ADMIN"); stateless, CSRF off. Answers use the kit's ApiResponse envelope.
@PostMapping("/api/tenants") ResponseEntity<ApiResponse<TenantView>> create(@RequestBody NewTenantRequest r, @AuthenticationPrincipal Jwt who); // 201, Location
@GetMapping("/api/tenants") ApiResponse<List<TenantView>> list(@RequestParam(required = false) String status);
@GetMapping("/api/tenants/{id}") ApiResponse<TenantDetail> get(@PathVariable String id);   // record, steps, exports, history
@PatchMapping("/api/tenants/{id}") ApiResponse<TenantView> update(...);  // name, plan, requestsPerSecond, add/remove custom hosts,
                                                                         // offboarding policy (not once offboarding); publishes
@PostMapping("/api/tenants/{id}/suspend")  ApiResponse<TenantView> suspend(@RequestBody Reason r);   // {reason: 1..500}
@PostMapping("/api/tenants/{id}/resume")   ApiResponse<TenantView> resume();
@PostMapping("/api/tenants/{id}/offboard") ApiResponse<TenantView> offboard();  // from provisioning (no step running), active, suspended
@PostMapping("/api/tenants/{id}/retry")    ApiResponse<TenantDetail> retry();   // 409 when no step is failed
@PutMapping("/api/tenants/{id}/placements/{context}") ApiResponse<TenantView> move(@RequestBody Move m); // suspended only (the T§7 runbook)
@PostMapping("/api/tenants/republish")     ApiResponse<Map<String, Integer>> republish();   // {"count": n}
public record TenantView(/* the contract's fields + statusReason, createdAt */) {}
public class TenantChange {
    public Tenant create(Tenant tenant, String actor);          // insert + history "CREATED" + start PROVISION process (Task 4); no publish (R2)
    public Tenant moveTo(String id, TenantStatus next, String reason, String actor);  // illegal -> AppException(CONFLICT, "tenant <id> is <status>")
}
```

The actor is the JWT's `preferred_username`, or else `sub`. It goes into history and MDC `consoleUser`.

- [ ] **Step 1: Write the failing tests.**
  - `TenantStatusTest`: `allowedMoves` (the comment above) and `everythingElseRefused`. Use a
    parameterized test over all 25 pairs.
  - `TenantApiIntegrationTest`, with a JWT from Spring Security test's `jwt()` carrying
    `realm_access.roles=["platform-admin"]`:
    - `createAnswers201WithLocationAndStartsProvisioning`: the status is `provisioning`, the process
      has 6 pending steps, and nothing is on the outbox;
    - `badRequestIs400NamingFieldsAndWritesNothing`;
    - `existingIdIs409`;
    - `suspendPublishesSuspendedWithReason`;
    - `resumePublishesActive`;
    - `suspendOfProvisioningTenantIs409`;
    - `offboardFromActiveStartsTheOffboardProcess`;
    - `offboardWhileAStepRunsIs409`;
    - `retryWithoutFailedStepIs409`;
    - `moveOnlyWhenSuspended`;
    - `patchAfterOffboardingCannotChangeThePolicy`;
    - `republishWritesEveryNonRemovedTenant`;
    - `everyChangeIsInHistoryWithTheActor`.
  - `SecurityIntegrationTest`:
    - `noTokenIs401AuthRequired`;
    - `tokenWithoutPlatformAdminIs403`;
    - `healthIsOpen`;
    - `onlyHealthIsExposed`: `/actuator/env` is 404.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): API behind platform-admin, status changes and history`.

### Task 4: The step engine (T§5.6 "each can be re-run, and records its progress")

**Files:**
- Create in `J/lifecycle/`: `Process`, `StepState`, `StepResult`, `StepRun`, `LifecycleStep`,
  `StepStore`, `LifecycleRunner`, `StepFailedException`, `StepErrors`, `Processes`.
- Tests: `UT/lifecycle/StepErrorsTest`, `IT/lifecycle/LifecycleRunnerIntegrationTest`.

**Interfaces (Produces):**

```java
public enum Process { PROVISION, OFFBOARD }
public enum StepState { PENDING, RUNNING, WAITING, DONE, FAILED, SKIPPED }
public sealed interface StepResult permits StepResult.Done, StepResult.Waiting, StepResult.Skipped {
    record Done(JsonNode detail) implements StepResult {}
    record Waiting(Instant until, String reason, JsonNode detail) implements StepResult {}
    record Skipped(String reason) implements StepResult {} }
public record StepRun(Process process, String step, int attempt, Instant attemptStartedAt, JsonNode detail) {}
public interface LifecycleStep { String name(); Process process(); StepResult run(Tenant tenant, StepRun run); }
public final class Processes {
    public static final List<String> PROVISION = List.of("identity", "database", "migrate", "seed-flags", "seed-admin", "activate");
    public static final List<String> OFFBOARD = List.of("export", "handover", "grace", "drop-database", "delete-identity",
            "delete-flags", "delete-audit-with-data", "mark-removed", "delete-audit-after-retention"); }
public class StepStore {
    public void start(String tenantId, Process p, List<String> steps);   // rows PENDING, positions 0..n-1; idempotent
    public List<StepRow> of(String tenantId);  public Optional<StepRow> current(String tenantId, Process p);
    public StepRun begin(String tenantId, Process p, String step, Instant now);   // RUNNING; attempt+1 when coming from PENDING or a retried FAILED
    public void finish(String tenantId, Process p, String step, StepResult result, Instant now);
    public void fail(String tenantId, Process p, String step, String error, Instant now);
    public boolean retry(String tenantId);  // FAILED -> PENDING (keeps attempt and detail); false when none failed
    public void wake(String tenantId, Process p, String step);  // WAITING -> PENDING (hand-over confirmed)
}
public class LifecycleRunner {   // @Scheduled(fixedDelayString = "${elioo.tenant-registry.step-poll}")
    void tick();                 // every tenant with an open process, oldest first, one step each, on this one thread
    public void runDue(String tenantId);
}
public final class StepErrors { public static String describe(Throwable e); }  // class simple name + message, <= 500 chars, URLs' userinfo and
                                                                               // anything after "password=", "secret=", "token=" replaced by ***
```

Runner rule. For a tenant, take the first step of its open process that is not `DONE` or `SKIPPED`:
- `FAILED`: stop until a retry.
- `WAITING` with `until` after now: stop.
- Otherwise `begin`, call `run`, and record the result. An exception becomes `fail(StepErrors.describe(e))`
  and one WARN with the tenant, step and attempt.

A row left `RUNNING` at start-up (a crash) is set back to `PENDING` with the same attempt, so the step
re-runs. Steps must therefore be idempotent (Review Focus 3).

- [ ] **Step 1: Write the failing tests.**
  - `StepErrorsTest`: `secretsAndUserinfoAreMasked` (`jdbc:postgresql://u:pw@h/db`, `password=x`) and
    `longMessagesCut`.
  - `LifecycleRunnerIntegrationTest`, with three test steps (`@TestConfiguration`):
    - `stepsRunInOrderAndRecordDone`;
    - `failureStopsTheProcessAndRecordsTheError`;
    - `retryResumesFromTheFailedStepOnly`: earlier steps are not run again, and the attempt is 2;
    - `waitingStepIsPolledUntilDone`;
    - `skippedStepIsPassed`;
    - `runningRowAtStartupIsRunAgain`;
    - `oneTenantFailingDoesNotBlockAnother`;
    - `errorTextNeverHoldsASecret`.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement. `TenantChange.create` calls `StepStore.start(id, PROVISION, Processes.PROVISION)`,
  and `moveTo(OFFBOARDING)` calls it with `OFFBOARD` and sets `offboarding_started_at`.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): recorded, resumable lifecycle steps`.

### Task 5: Database step: schemas and roles in each context database (T§5.6 step 2, R11)

**Files:**
- Create `J/database/ContextDatabases` (one small Hikari pool per alias: `maximum-pool-size=2`,
  `connection-timeout=3000`), `DatabaseProvisioner`, `DatabaseStep` ("database") and
  `DropDatabaseStep` ("drop-database").
- Create `IT/support/ContextDatabase`: Postgres 17 with database `clinic`. Its init is plan 1's
  `bootstrap.sql`, rendered once per test service (`{{service}}` = `appointment`, then `billing`),
  then `P/docker/context-db-bootstrap.sql`.
  - `scripts/build-tenant-registry.sh` copies `S/kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql`
    and plan 1's `provision-tenant.sql` into `$OUT/src/integrationTest/resources/tenancy/`. A missing
    file fails as `FAIL tenant-registry: no tenancy SQL`.
- Test: `IT/database/DatabaseStepIntegrationTest`, with two context containers: aliases `shared-1` and
  `acme-db`.
- **Before Step 1**, run `git merge feat/tenancy-analytics` into this branch: plan 1 Task 9 must have landed
  `bootstrap.sql` and `provision-tenant.sql`. If it has not, stop and wait for it; never write a stand-in.

**Interfaces (Produces):**

```java
public class ContextDatabases { public DataSource of(String alias); }   // NOT_FOUND-free: unknown alias -> IllegalStateException
public class DatabaseProvisioner {
    public void provision(String alias, String slug, String context, List<String> services);   // one transaction
    public void drop(String alias, String slug, String context);                               // one transaction; absent = no-op
}
```

`provision` runs these as `tenant_provisioner`. Every name is built by `Slug` and quoted with
`quote_ident`-equivalent code, never from input text.
- `SET LOCAL createrole_self_grant = 'set, inherit'`.
- `CREATE SCHEMA IF NOT EXISTS t_x AUTHORIZATION tenant_owner`.
- Create `t_x__<ctx>_rw` and `_ro` (`NOLOGIN`) when they are missing from `pg_roles`.
- `GRANT USAGE ON SCHEMA t_x TO` both.
- `ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA t_x`:
  - `GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO _rw`;
  - `GRANT USAGE, SELECT ON SEQUENCES TO _rw`;
  - `GRANT SELECT ON TABLES TO _ro`.
- `GRANT ref_reader, tenant_platform TO` both, which inherit.
- For each service: `GRANT <role> TO app_<service> WITH INHERIT FALSE, SET TRUE`, for both roles.

`drop`:
- `DROP SCHEMA IF EXISTS t_x CASCADE`;
- `DROP OWNED BY` both roles, when they exist;
- `DROP ROLE IF EXISTS` both.

- [ ] **Step 1: Write the failing tests** (`DatabaseStepIntegrationTest`).
  - `schemaOwnedByTenantOwner`.
  - `appLoginCanSetRoleButDoesNotInherit`: as `app_appointment`, `SET ROLE t_acme__clinic_rw` works.
    A table `migrator_appointment` creates in `t_acme` is then readable after `SET ROLE`, and not
    without it (SQLState `42501` or `42P01`).
  - `newTableNeedsNoGrantOfItsOwn`: a table the migrator creates later is writable through `_rw` and
    read-only through `_ro`.
  - `otherTenantSchemaDenied`: after `SET ROLE t_acme__clinic_rw`, `SELECT` from `t_beta.x` gives
    `42501`.
  - `databaseStepRunsTwice` (Review Focus 3): run `provision` twice, with no error and no duplicate
    grant.
  - `eachContextGoesToItsPlacement`: `acme-db` holds `t_acme`, and `shared-1` does not.
  - `dropLeavesNoSchemaNoRoleNoGrant`: no `t_acme` in `pg_namespace`, no role in `pg_roles`, no row
    in `pg_default_acl` or `pg_auth_members` for them. A second `drop` is a no-op.
  - `dropLeavesOtherTenantsAlone`.
  - `sameGrantsAsThePlanOneReference`: provision `acme` with `DatabaseProvisioner`, and `beta` by
    running `provision-tenant.sql` as a superuser. Their rows in `pg_auth_members`, `pg_default_acl`
    and `pg_namespace` match once the names are mapped.
  - `refReadableThroughTheTenantRole`: a `ref.code` table that `migrator_appointment` creates is
    readable after `SET ROLE t_acme__clinic_ro`.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement. The two steps read `tenant.placements()` and the context's `services`
  from `RegistryProperties`.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): per-context tenant schemas and roles, created and dropped`.

### Task 6: The Keycloak overlay per tenant realm, with organizations and API clients (T§5.7)

**Files:**
- Modify `K/apply-overlay.sh`, `K/overlay-lib.sh`, `K/conformance.sh`, `K/overlay.env.example`,
  `K/README.md` (sections "Tenancy" and "Conformance per tenant realm") and `K/GO-LIVE.md` (step 7:
  the registry's admin account).
- Modify `scripts/build-keycloak-overlay.sh` (new steps). Create `tests/keycloak/tenant.env`: the
  demo's values plus `TENANCY=shared-realm` and `REGISTRY_CONSOLE_*`.
- Copy the changed `apply-overlay.sh` and `overlay-lib.sh` byte for byte to `P/overlay/` (checked).

**New overlay variables** (file or environment):
- `TENANCY`: unset (today's overlay), `tenant-realm` or `shared-realm`.
- `TENANT_ID`: required with `tenant-realm`; a slug.
- `TENANT_REALM_PREFIX`: default `t-`. With `tenant-realm`, `KC_REALM` must equal
  `$TENANT_REALM_PREFIX$TENANT_ID`, else exit 2.
- `API_CLIENT_ROLES`: comma-separated, each one of `ROLES`; required with `--api-client`.
- `API_CLIENT_AUTH`: `client-secret` (default) or `private-key-jwt`, the latter with
  `API_CLIENT_JWKS_URL` (`https://`).
- `GATEWAY_ORIGINS`: with `tenant-realm`, a comma-separated list of origins (`<scheme>://<host>[:<port>]`).
  The gateway client's redirect URIs become `<origin>/login/oauth2/code/tenant-<TENANT_ID>`, its post-logout
  redirect URIs `<origin>/` and its web origins `<origin>`, one of each per origin (plan 3 R18), added and
  never removed. Required with `tenant-realm`.
- `REGISTRY_CONSOLE_CLIENT_ID` and `REGISTRY_CONSOLE_BASE_URL`: both or neither. Then the overlay
  ensures the realm role `platform-admin` and that confidential client, exactly as for the audit
  console (generalise `ensure_audit_console_client` into `ensure_console_client ID BASE_URL ROLE`).
- With `TENANCY=shared-realm` and `AUDIT_CONSOLE_*` set, the realm role `platform-auditor` is also
  ensured.

**New flags:**
- `--create-realm`: with `TENANCY=tenant-realm` only. It creates `KC_REALM` (enabled) when missing,
  then runs the overlay as usual. Output: `created realm <r>`.
- `--api-client SLUG`: the whole overlay, then the client `api-<SLUG>`. With `tenant-realm`, `SLUG`
  must equal `TENANT_ID`. The client is:
  - confidential, service accounts on, standard flow, implicit and direct grants off;
  - default scopes `basic`, `roles` and the audience scope;
  - client mappers `tenant_id=<SLUG>` and `tenant_mode=api-client` (hardcoded claim; access token,
    introspection, `jsonType.label=String`);
  - service-account realm roles `API_CLIENT_ROLES`, added and never removed;
  - for `private-key-jwt`: `clientAuthenticatorType=client-jwt`, `use.jwks.url=true`, `jwks.url`.

  It never prints a secret. The hint line names where to read it.

**What `TENANCY` ensures**, each reported with the usual created, changed, added and kept lines:
- `tenant-realm`:
  - the client scope `<SYSTEM_AUDIENCE>-tenant` with the hardcoded mapper `tenant_id=<TENANT_ID>`,
    as a realm default scope and a default scope of the gateway, mobile, audit-console and test
    clients;
  - on each of those clients, a hardcoded client mapper `tenant_mode=realm` (R10).
- `shared-realm`:
  - `organizationsEnabled=true`, raised and never lowered;
  - the client scope `organization`, created when missing;
  - in that scope, the mapper `tenant_id` (`oidc-organization-membership-mapper`,
    `claim.name=tenant_id`, `multivalued=false`, access, id and introspection on) and a hardcoded
    `tenant_mode=organization`;
  - in that scope, also the mapper `organization` (`oidc-organization-membership-mapper`,
    `claim.name=organization`, `multivalued=true`, `addOrganizationId=true`), so the claim is an object of
    alias → `{"id"}` (plan 3 `TokenClaims`);
  - `organization` as an optional client scope of the gateway and mobile clients.

Every mapper this overlay adds sets `access.token.claim`, `id.token.claim` and `introspection.token.claim` to
`true`: the gateway judges tenant claims from the introspection answer only (plan 3 R4).

**Conformance:**
- Configuration checks:
  - `tenant-scope`, `tenant-mode-clients` (tenant realm);
  - `organizations-enabled`, `organization-tenant-mapper` (shared realm);
  - `api-client` with `--api-client SLUG`: the mappers, the service account and no direct grants.
- Token checks (`--tokens`):
  - `token-tenant-id`, `token-tenant-mode` (tenant realm, through the test client);
  - `client-token-tenant` (`--api-client`, client credentials, with the secret read through the
    admin API).
- `--each-tenant-realm`: lists the realms named `$TENANT_REALM_PREFIX*` through the admin API and runs
  the configuration level on each, with `KC_REALM=<realm>` and `TENANT_ID=<realm minus prefix>`. It
  prints `realm <name>: <p> passed, <f> failed` for each, then the usual total line.

- [ ] **Step 1: Add the failing harness steps** to `build-keycloak-overlay.sh`, after the existing ones:
  - `tenant-realm-create`: `TENANCY=tenant-realm TENANT_ID=acme KC_REALM=t-acme KC_ADMIN_REALM=master GATEWAY_ORIGINS=http://acme.localhost:8080`
    with `--create-realm --test-client`. Exit 0, `expect_line 'created realm t-acme'`.
  - `tenant-realm-again`: the same again. `overlay: 0 changes`.
  - `tenant-realm-redirects`: with `GATEWAY_ORIGINS=http://acme.localhost:8080,https://care.example.org`, the
    gateway client holds both `…/login/oauth2/code/tenant-acme` redirect URIs and both `…/` post-logout URIs.
  - `refuse-realm-name`: `KC_REALM=acme`. Exit 2, `expect_line "KC_REALM must be t-acme"`.
  - `refuse-create-realm-without-tenancy`: `--create-realm` with `TENANCY` unset. Exit 2.
  - `tenant-realm-token`: `run_conformance … --tokens` on `t-acme`. `token-tenant-id` and
    `token-tenant-mode` are ok, and the decoded claims are `tenant_id=acme`, `tenant_mode=realm`.
  - `tenant-realm-api-client`: `--api-client acme`. Then a client-credentials token of `api-acme` has
    `tenant_id=acme`, `tenant_mode=api-client`, and `realm_access.roles` holds `API_CLIENT_ROLES`.
  - `shared-realm`: `tests/keycloak/tenant.env` on the demo realm. `organizationsEnabled` is true; the
    `organization` scope holds the two mappers; the roles `platform-admin` and `platform-auditor` exist.
  - `shared-realm-organization-token`:
    - create organizations `acme` and `beta` through the admin API (alias = name, domain
      `<alias>.tenants.internal`);
    - make the test user a member of both;
    - a direct grant with `scope=openid organization:acme` has `tenant_id` `"acme"` (a string),
      `tenant_mode=organization` and `organization` = `{"acme":{"id":"<the organization's id>"}}`, in the token
      and in the introspection answer;
    - with no organization scope, it has neither claim.
  - `shared-realm-api-client`: `--api-client beta`. The token has `tenant_id=beta`,
    `tenant_mode=api-client`.
  - `conformance-each-tenant-realm`: creates `t-beta` as above; `--each-tenant-realm` prints
    `realm t-acme: … 0 failed` and `realm t-beta: … 0 failed`.
  - `untenanted-unchanged`: the original demo overlay without `TENANCY` on the demo realm still prints
    `overlay: 0 changes` after the shared-realm run. A shared realm's additions are only added, never
    removed.
- [ ] **Step 2:** Run `bash scripts/build-keycloak-overlay.sh`. Expected: `FAIL keycloak: tenant-realm-create: …`.
- [ ] **Step 3:** Implement. Keep bash 3.2. The hardcoded mappers use `oidc-hardcoded-claim-mapper`
  with `claim.value`. If Keycloak 26.8.2 puts a list in `tenant_id` despite `multivalued=false`, record
  the observed shape in the README and make the step assert it. Plan 3 reads that shape.
- [ ] **Step 4:** Run `bash scripts/build-keycloak-overlay.sh`. Expected: every step `ok`. Then
  `bash scripts/check-skill.sh platform`. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(keycloak): overlay per tenant realm, organizations, API clients; conformance per realm`.

### Task 7: Identity steps, against a real Keycloak (T§5.6 steps 1 and 4, offboarding identity)

**Files:**
- Create in `J/identity/`: `OverlayRunner`, `OverlayRequest`, `OverlayResult`, `KeycloakAdmin`,
  `IdentityStep` ("identity"), `SeedAdminStep` ("seed-admin"), `DeleteIdentityStep`
  ("delete-identity"), `Credentials`.
- Modify `J/api/LifecycleController`: add `POST /api/tenants/{id}/credential` and
  `POST /api/tenants/{id}/first-admin/password`.
- Create:
  - `IT/support/KeycloakContainer`: `quay.io/keycloak/keycloak:26.8.2` with `start-dev`,
    `KC_BOOTSTRAP_ADMIN_*` and `KC_HEALTH_ENABLED`, waiting on port 9000 `/health/ready`. It copies
    `/opt/keycloak/bin/kcadm.sh` and `/opt/keycloak/bin/client/keycloak-admin-cli-26.8.2.jar` out with
    `copyFileFromContainer` into a temp `bin/` and `bin/client/`, which becomes `kcadm` and is chmod
    755;
  - `IT resources/overlay-test.env`: `SYSTEM_AUDIENCE=health-api`, `ROLES=patient,doctor,admin`, the
    gateway and mobile clients, `ENVIRONMENT=dev`.
- Test: `IT/identity/IdentityIntegrationTest`. The shared realm `shared` is made in `@BeforeAll` through
  the admin API, then the overlay is run on it with `TENANCY=shared-realm`.

**Interfaces (Produces):**

```java
public record OverlayRequest(String realm, String tenancy /* tenant-realm | shared-realm */, String tenantId,
        boolean createRealm, String apiClientSlug, List<String> apiClientRoles, String apiClientAuth, String jwksUrl,
        List<String> gatewayOrigins /* keycloak.gatewayOrigin with {host} = each of the tenant's hosts */) {}
public record OverlayResult(int changes, List<String> lines) {}
public class OverlayRunner {
    public OverlayRunner(RegistryProperties.Keycloak settings, Duration timeout /* 10m */);
    public OverlayResult run(OverlayRequest request);   // bash <overlayDir>/apply-overlay.sh --env <tmp 0600 file> [--create-realm] [--api-client s];
                                                        // env: KCADM, KC_URL, KC_ADMIN_USER, KC_ADMIN_PASSWORD (never in the file);
                                                        // the file = the system's overlay env (settings.overlayEnv) with KC_REALM, KC_ADMIN_REALM,
                                                        // TENANCY, TENANT_ID, GATEWAY_BASE_URL (the first origin), GATEWAY_ORIGINS, API_CLIENT_* replaced; exit != 0 ->
                                                        // StepFailedException("overlay exited <n>: <last FAIL line>"); output lines logged at INFO
}
public class KeycloakAdmin {   // RestClient on <url>/admin/realms; password grant on adminRealm/admin-cli, token reused until 30 s before expiry
    public boolean realmExists(String realm);  public void deleteRealm(String realm);                         // 404 = done
    public void setClientSecret(String realm, String clientId, String secret);
    public String rotateClientSecret(String realm, String clientId);                                         // POST …/client-secret
    public String ensureOrganization(String realm, String alias, String name, String domain);                // id; existing alias -> its id
    public void deleteOrganization(String realm, String organizationId);
    public List<String> organizationMembers(String realm, String organizationId);
    public int organizationsOf(String realm, String userId);
    public String ensureUser(String realm, String username, String email, String realmRole);                // id; required action UPDATE_PASSWORD
    public void addMember(String realm, String organizationId, String userId);                             // already a member = done
    public String resetTemporaryPassword(String realm, String userId);                                     // 24 random chars, temporary=true
    public void deleteUser(String realm, String userId);  public void deleteClient(String realm, String clientId);
}
public class Credentials {
    public String issueApiClientSecret(String tenantId);       // 409 unless api-client mode with client-secret; rotates; history "CREDENTIAL_ISSUED"
    public String resetFirstAdminPassword(String tenantId);    // 409 unless seed-admin is done; history "FIRST_ADMIN_PASSWORD_RESET"
}
// POST /api/tenants/{id}/credential            -> 200 {"clientId":"api-acme","clientSecret":"…"}  (Cache-Control: no-store)
// POST /api/tenants/{id}/first-admin/password  -> 200 {"username":"…","temporaryPassword":"…"}  (no-store)
```

What the steps do:
- `IdentityStep`, per mode (R9):
  - `realm`:
    - the overlay with `tenant-realm`, `--create-realm` and `gatewayOrigins` = `gateway-origin` with `{host}`
      replaced by each of the tenant's hosts;
    - `setClientSecret` for the gateway client, and for the audit-console client when its secret is
      configured;
    - with `api-client` as well, the overlay again with `--api-client <slug>` in `t-<slug>`.
  - `organization`: `ensureOrganization(sharedRealm, slug, name, slug + "." + suffix)`.
  - `api-client` alone or with `organization`: the overlay on the shared realm with `shared-realm` and
    `--api-client <slug>`.
  - Every API client gets `API_CLIENT_ROLES` = `keycloak.api-client-roles`.
  - A later `PATCH` that changes a `realm` tenant's hosts re-runs the overlay with the new origins (redirect
    URIs are only added, so a removed host's URIs stay until the realm is deleted).
  - Finally, the identity is written into the record (no publish).
- `SeedAdminStep`:
  - `realm`: `ensureUser(t-<slug>, …, firstAdminRole)`;
  - `organization`: `ensureUser(sharedRealm, …)`, then `addMember`;
  - `api-client` only: `Skipped`.
  - The user id goes into the step detail.
- `DeleteIdentityStep`, idempotent:
  - delete the realm;
  - or, for an organization, list its members, delete it, then delete each member with no
    organization left (R14);
  - then delete `api-<slug>` in the shared realm when it is there.

- [ ] **Step 1: Write the failing tests** (`IdentityIntegrationTest`; Keycloak, registry Postgres;
  steps called directly).
  - `realmModeCreatesTheRealmAndTokensCarryTenantClaims`:
    - after `identity` and `seed-admin` for `acme` (`realm`, `api-client`), realm `t-acme` exists;
    - a client-credentials token of `api-acme` has `tenant_id=acme`, `tenant_mode=api-client`;
    - after the test enables direct grants on the gateway client and sets the first admin's password
      through `resetTemporaryPassword` plus an admin update, a password-grant token has
      `tenant_id=acme`, `tenant_mode=realm` and the role `admin`.
  - `gatewayClientSecretIsTheSharedOne`: client credentials with the configured secret work on `t-acme`.
  - `gatewayClientHasRedirectAndLogoutUriPerHost`: `acme` with hosts `acme.example.org` and
    `care.example.org` (origin `https://{host}`) has both redirect URIs `…/login/oauth2/code/tenant-acme` and both
    post-logout URIs.
  - `introspectionCarriesTenantClaims`: introspecting a `t-acme` user token as the gateway client answers
    `tenant_id=acme` and `tenant_mode=realm`; an `organization:beta` token in the shared realm answers
    `tenant_id`, `tenant_mode` and `organization` with beta's id.
  - `apiClientHasClientCredentialsOnly`: `api-acme` has service accounts on and standard flow, implicit and
    direct grants off.
  - `organizationModeTokenCarriesTheActiveOrganization`: `beta` (`organization`) and `gamma`
    (`organization`) share the first admin's username. One user is a member of both. A token with
    `organization:beta` has `tenant_id=beta`.
  - `identityStepIsIdempotentAfterACrash` (Review Focus 3): run `identity` for `acme` twice. The second
    run succeeds and the overlay reports `0 changes`.
  - `issuingTheCredentialRotatesTheSecret`: the old secret gets 401 at the token endpoint and the new
    one works. The registry's database and log hold neither (grep the captured log).
  - `resetFirstAdminPasswordIsTemporary`: the user has `UPDATE_PASSWORD` among its required actions.
  - `overlayFailureFailsTheStepWithoutSecrets`: a wrong admin password makes the step fail with
    `overlay exited 1: FAIL overlay: cannot sign in`, and no password in the error.
  - `deleteIdentityRemovesRealmOrganizationClientAndOrphanUsers`: after deleting `beta`, the user
    member of `gamma` stays and a user only in `beta` is gone. `t-acme` is 404. A second run is a no-op.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): identity, first admin and credential hand-over through the overlay and the admin API`.

### Task 8: Migrate, activate, and the migration reports (T§5.4 migrator, T§5.6 steps 3 and 5)

**Files:**
- Create:
  - `J/messaging/MigrationReport`, `MigrationReportListener`;
  - `J/lifecycle/MigrateStep` ("migrate"), `ActivateStep` ("activate");
  - `J/config/KafkaConfig`: String deserializers, group `tenant-registry`, ack mode `record`, and
    listeners only when `elioo.messaging.enabled`.
- Test: `IT/lifecycle/ProvisioningFlowIntegrationTest`. It uses the registry Postgres, one context
  Postgres and Kafka, with `@MockitoBean OverlayRunner, KeycloakAdmin`, and `elioo.tenant-registry.flags.url`
  blank.

**Interfaces (Produces):**

```java
public record MigrationReport(String tenantId, String service, String context, String status, String error, Instant at) {
    public static MigrationReport parse(String json);   // validated against plan 1's tenant-migration schema; throws IllegalArgumentException
}
public class MigrationReportListener {   // @KafkaListener(topics = "platform.tenant-migration.v1", groupId = "tenant-registry")
    public void onReport(ConsumerRecord<String, String> record);
    // upsert migration_report keeping the newest `at`; ACTIVE + failed -> TenantChange.moveTo(SUSPENDED, "migration failed: <service>/<context>", "system:migrator")
}
public class MigrateStep implements LifecycleStep {
    // detail {"publishedAttempt": n}: when < run.attempt(): TenantEvents.published(tenant) (status provisioning) and save it.
    // expected = for each placement context, each of its services; a report counts when at >= run.attemptStartedAt() (R3)
    // any failed -> StepFailedException("migration failed: <service>/<context>: <error>")
    // all succeeded -> Done; now > attemptStartedAt + migrationTimeout -> StepFailedException("timed out waiting for: a/clinic, …")
    // else Waiting(now + stepPoll, "waiting for: …")
}
public class ActivateStep implements LifecycleStep { }   // TenantChange.moveTo(ACTIVE, null, "system:registry") -> publishes active
```

- [ ] **Step 1: Write the failing tests** (`ProvisioningFlowIntegrationTest`). The test publishes the
  reports with a plain `KafkaTemplate`.
  - `publishesProvisioningOnlyAfterSchemasExist`: when the first `platform.tenant.v1` record for
    `acme` is read, `t_acme` already exists in the context database.
  - `tenantBecomesActiveAfterEveryContextReports`: two services on `clinic`. After one report it is
    still `provisioning`, with `waiting for: billing/clinic`. After both, it is `active`, and the last
    record on the topic says `active`.
  - `failedReportLeavesProvisioningWithError`: the console detail shows
    `migration failed: appointment/clinic: <error>`.
  - `retryRepublishesAndIgnoresReportsFromTheEarlierAttempt` (Review Focus 4):
    - attempt 1 gets a failed report;
    - after the retry, a second `provisioning` record is on the topic;
    - a `succeeded` report with an `at` before attempt 2 does not count, and one after it does.
  - `reportFromAnEarlierAttemptIsIgnored` (Review Focus 4).
  - `timeoutFailsTheStep`: `migrationTimeout=2s`.
  - `failedReportForActiveTenantSuspendsIt`: the record and the topic say `suspended` with the reason.
  - `duplicateSuccessDoesNotResumeASuspendedTenant` (Review Focus 4).
  - `invalidReportIsCountedAndSkipped`: `registry.reports.invalid` is 1, and the next valid report is
    processed.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement. Register `seed-flags` and `seed-admin` in this task's flow test as
  `Skipped` when flags are off or the mode is `api-client` only.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): migrate step waits for every context, then activates; failures suspend`.

### Task 9: The flags server: per-tenant overrides, API and console (T§5.7 Flags, I4)

**Files:**
- Create:
  - `FJ/tenant/TenantOverrides.java`;
  - `FJ/tenant/TenantOverridesController.java` (API);
  - `FJ/tenant/TenantSwitchesController.java` (console);
  - `F/src/main/resources/templates/tenants.html`.
- Modify:
  - `FJ/config/FlagsServerProperties.java`: `List<String> tenantTokens`, 0–2 tokens, each at least 32
    characters, none in another list; the old 4-argument constructor stays, passing `List.of()`;
  - `FJ/config/SecurityConfig.java`: chain `@Order(3)` on `/flags/tenants/**` with
    `Bearer <tenant token>`, stateless; no tokens configured means every request is 401; the form
    chain becomes `@Order(4)`;
  - `FJ/audit/Actor.java`: `Actor.tenantRegistry()` = `("tenant-registry", SYSTEM)`;
  - `FJ/api/RegistrationRequest.java` (the reserved service name) and `FJ/console/StaleFlags.java`;
  - `F/src/main/resources/views/view-navbar.html`: a link to `/flags/tenant-switches`;
  - `F/src/main/resources/application.properties`: `elioo.flags-server.tenant-tokens=${FLAGS_TENANT_TOKENS:}`;
  - `F/README.md`, "Per-tenant switches" section.
- Tests:
  - `F/src/test/java/com/elioo/flags/tenant/TenantOverridesTest.java`;
  - `FIT/TenantOverridesIntegrationTest.java`, `FIT/TenantSwitchesPageIntegrationTest.java`;
  - modify `FlagsServerPropertiesTest` (new cases only).

**Interfaces (Produces):**

```java
public final class TenantOverrides {
    public static final String PREFIX = "tenant.";             // property "tenant.<slug>.<feature>" (plan 1's R11); PropertyString,
                                                               // value "true" | "false", fixed values {false, true}
    public static String name(String slug, String feature);    // > 100 characters -> IllegalArgumentException("overrides.<feature>: name longer than 100 characters")
    public TenantOverrides(FeatureStore features, PropertyStore properties, TransactionOperations tx);
    public Map<String, Boolean> get(String slug);              // feature uid -> value, sorted
    public SetResult set(String slug, Map<String, Boolean> overrides);  // all or nothing; a feature not in the store -> IllegalArgumentException
    public void clear(String slug, String feature);
    public int removeAll(String slug);                         // every property named tenant.<slug>.*; 0 when none
    public record SetResult(int set, int unchanged) {}
}
// chain 3, Bearer tenant token:
@GetMapping("/flags/tenants/{slug}/overrides")    Map<String, Boolean> get(...);
@PutMapping("/flags/tenants/{slug}/overrides")    SetResult put(@RequestBody OverridesBody body);  // {"overrides":{"route.x":false}}; 400 FIELD_INVALID
@DeleteMapping("/flags/tenants/{slug}")           Map<String, Integer> delete(...);                // {"removed": n}
// chain 4 (form login): GET /flags/tenant-switches?tenant=<slug>; POST /flags/tenant-switches/{slug}/{uid} with value=true|false|clear (CSRF)
```

Rules:
- The slug matches the contract's pattern; else 400.
- Every write goes through the audited `PropertyStore`. That writes `CREATE`, `UPDATE` and `DELETE`
  rows with target `PROPERTY`. The actor is `Actor.tenantRegistry()` for the API and the console user
  for the page.
- `Registrar` refuses the service name `tenant` (400, `service: reserved`), so no switch is ever named
  `tenant.…`.
- `StaleFlags` leaves out every property starting with `tenant.`.

- [ ] **Step 1: Record the counts.** Run `bash scripts/build-flags-server.sh` and note the unit and
  integration counts.
- [ ] **Step 2: Write the failing tests.**
  - `TenantOverridesTest` (ff4j's in-memory stores):
    - `overrideIsATenantProperty`: `tenant.acme.route.GET./x` with fixed values `{false, true}`;
    - `unknownFeatureRefusedAndNothingWritten`;
    - `overrideNameOver100CharactersIs400` (Review Focus 5);
    - `removeAllDeletesOnlyThatTenant`: `acme`'s are gone; `acme-2`'s and `beta`'s stay;
    - `setTwiceCountsUnchanged`.
  - `TenantOverridesIntegrationTest`:
    - `propertyFeedShowsTheOverride`: `GET /ff4j/propertyStore/properties` holds it, and the kit's
      `FlagDocument` copy reads it;
    - `overridesAreAuditedAsTheRegistry`;
    - `noTenantTokenConfiguredAnswers401`;
    - `readTokenCannotWriteOverrides`: 401;
    - `serviceNamedTenantRefused` (Review Focus 5);
    - `overridesAreNotStale` (Review Focus 5);
    - `registrationKeepsOverrides`;
    - `deleteIsIdempotent`.
  - `TenantSwitchesPageIntegrationTest`:
    - `pageListsEveryRouteFlagWithTheTenantsOverride`;
    - `switchingOffForOneTenantLeavesGlobalOn`;
    - `clearRemovesTheOverride`;
    - `csrfRequired`;
    - `badSlugIs400`;
    - `valuesAreHtmlEscaped`.
  - `FlagsServerPropertiesTest`:
    - `tenantTokensOptional`;
    - `tenantTokenInAnotherListRefused`;
    - `toStringMasksTenantTokens`.
- [ ] **Step 3:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** Run `bash scripts/build-flags-server.sh`. Expected: `ok`, with each count at least the
  Step 1 count plus the new tests.
- [ ] **Step 6:** Commit `feat(flags-server): per-tenant route overrides as ff4j properties, API and console page`.

### Task 10: The registry's flags steps (T§5.6 step 4, offboarding flags)

**Files:**
- Create `J/flags/FlagsClient`, `SeedFlagsStep` ("seed-flags") and `DeleteFlagsStep` ("delete-flags").
- Test: `IT/flags/FlagsStepsIntegrationTest` (WireMock).

**Interfaces (Produces):**

```java
public class FlagsClient {   // RestClient, Bearer settings.token(); 5 s timeouts
    public boolean enabled();
    public void setOverrides(String slug, Map<String, Boolean> overrides);   // PUT /flags/tenants/{slug}/overrides; non-2xx -> StepFailedException("flags server answered <status>")
    public int removeAll(String slug);                                       // DELETE /flags/tenants/{slug}
}
// SeedFlagsStep: !enabled() or defaults empty -> Skipped("flags off" | "no default flags"); else setOverrides(slug, defaults) -> Done
// DeleteFlagsStep: !enabled() -> Skipped; else removeAll -> Done(detail {"removed": n})
```

- [ ] **Step 1: Write the failing tests:**
  - `seedSendsTheConfiguredDefaults`: the body equals `{"overrides":{"route.reports":false}}`, with
    the bearer token;
  - `seedSkippedWhenFlagsOff`;
  - `seedFailsOn400WithStatusOnly`: the error is `flags server answered 400` and never holds the token;
  - `deleteRemovesAll`;
  - `deleteSkippedWhenFlagsOff`.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): seed and delete a tenant's flag overrides`.

### Task 11: The audit service: one chain set per (tenant, service), removed whole (T§5.7 Audit, R7)

**Files:**
- Create the changesets in `A/src/main/resources/db/changelog/`, appended to the master:
  - `add-tenant-columns.sql`:
    - `tenant_id text` on `audit_event`, `activity_record` and `audit_quarantine`, with
      `CHECK (tenant_id IS NULL OR tenant_id ~ '^[a-z][a-z0-9-]{1,30}$')`;
    - indexes `(tenant_id, occurred_at)` on the first two;
  - `create-tenant-removal-table.sql`: `audit.tenant_removal(tenant_id, stream, last_seq, last_hash,
    removed_at, command_id, PK (tenant_id, stream))`, written once, with no runtime grant;
  - `create-remove-tenant-function.sql`: `audit.remove_tenant_streams(p_tenant text, p_command uuid)
    RETURNS TABLE(stream text, last_seq bigint, last_hash char(64))`:
    - `SECURITY DEFINER`, `SET search_path = audit, pg_temp`; it refuses a non-slug;
    - it inserts a `tenant_removal` row from each `stream_head` row whose stream starts with
      `p_tenant || '/'` (`ON CONFLICT DO NOTHING`);
    - it deletes that tenant's rows from `audit_event`, `activity_record`, `audit_quarantine`,
      `chain_anchor` and `stream_head`;
    - it returns that tenant's `tenant_removal` rows;
    - `REVOKE … FROM PUBLIC; GRANT EXECUTE … TO "${runtimeUser}"`.
- Modify:
  - `AJ/store/AuditEventStore`: `append(String stream, String tenantId, IncomingAuditEvent e)`; the
    old `append(stream, e)` delegates with null;
  - `AJ/store/ActivityStore` and `AJ/store/QuarantineStore`: an optional tenant;
  - `AJ/adapter/in/messaging/AuditEventListener` and `ActivityListener`: read the header through
    `AJ/ingest/TenantHeader`;
  - `AJ/chain/ChainVerifier`: `verifyTenant(String tenantId)`, removed streams, and the tenant column
    check;
  - `AJ/config/AuditServiceProperties`: `Tenancy tenancy` (`@DefaultValue`);
  - `A/src/main/resources/application.properties`.
- Create:
  - `AJ/ingest/TenantHeader`;
  - `AJ/tenant/TenantCommandListener`, `TenantRemoval`, `TenantCommandResults` (a `KafkaTemplate`
    on the result topic);
  - `AJ/console/ConsoleAuditor.Action.TENANT_STREAMS_REMOVED`.
- Modify `KF/users/audit.yaml`:
  - Read and Describe on `platform.tenant-command.v1`, group `audit-tenant-commands`;
  - Write and Describe on `platform.tenant-command-result.v1`.
- Tests:
  - `A/src/test/java/com/elioo/audit/ingest/TenantHeaderTest`;
  - `AIT/tenant/TenantStreamsIntegrationTest`, `AIT/tenant/TenantRemovalIntegrationTest`;
  - extend `AIT/chain/ChainVerifierIntegrationTest` with new tests only.

**Interfaces (Produces):**

```java
public record Tenancy(boolean enabled, String issuerBaseUri, @DefaultValue("t-") String realmPrefix, String exportDestination) {}
    // elioo.audit.tenancy.*; env AUDIT_TENANCY_ENABLED (false), AUDIT_TENANT_ISSUER_BASE_URI, AUDIT_TENANT_EXPORT_DESTINATION;
    // enabled requires both URIs (Task 12 uses them)
public final class TenantHeader {
    public static final String NAME = "tenant-id";
    public static Optional<String> of(ConsumerRecord<?, ?> record);   // absent -> empty; present but not a slug -> InvalidAuditRecordException("tenant-id: not a tenant")
    public static String stream(String baseStream, Optional<String> tenant);   // "<slug>/<base>" or base
}
public class TenantRemoval {
    public List<RemovedHead> remove(String tenantId, UUID commandId);   // calls the function in one transaction, then ConsoleAuditor.record(
        // TENANT_STREAMS_REMOVED, "system:tenant-registry", [], null, {"tenant": id, "commandId": …, "head:<stream>": "<seq>:<hash>", …})
    public record RemovedHead(String stream, long lastSeq, String lastHash) {}
}
public class TenantCommandListener {   // only when elioo.audit.tenancy.enabled; @KafkaListener(topics = "platform.tenant-command.v1", groupId = "audit-tenant-commands")
    public void onCommand(ConsumerRecord<String, String> record);   // kind remove-audit -> TenantRemoval; kind export -> TenantExport (Task 12);
                                                                    // result on platform.tenant-command-result.v1, service "audit", context "audit"
}
```

`ChainVerifier` changes:
- A stream in `tenant_removal` with no rows and no head is intact (0 rows) when every digest head for
  it has `seq <= last_seq`, with an equal hash where `seq = last_seq`. Otherwise it is
  `Problem.REMOVED_HEAD_MISMATCH`.
- A row in a stream `<slug>/…` whose `tenant_id` is not `<slug>` is `Problem.TENANT_MISMATCH`.

- [ ] **Step 1: Record the counts.** Run `bash scripts/build-audit.sh` and note them.
- [ ] **Step 2: Write the failing tests.**
  - `TenantHeaderTest`: `absentHeaderKeepsTodaysStream`, `slugPrefixesTheStream` and `badValueRefused`.
  - `TenantStreamsIntegrationTest` (Postgres and Kafka; two services' topics; records with and
    without the header):
    - `eachTenantGetsItsOwnChain`: `acme/appointment.audit.v1:0` and `beta/appointment.audit.v1:0`
      each start at seq 1 with prev_hash 64 zeros;
    - `untenantedRecordsAreStoredAsToday`: stream `appointment.audit.v1:0` and `tenant_id` null;
    - `invalidTenantHeaderIsQuarantinedWithItsTenantUnset`;
    - `activityRecordCarriesTheTenant`;
    - `verifyAllIntactWithTenants`.
  - `TenantRemovalIntegrationTest`:
    - `removeAuditCommandDeletesTheTenantsStreamsWhole`: no `acme` row is left in any table, `beta`
      is untouched, and `verifyAll` is intact before the next digest;
    - `removalIsRecordedWithTheRemovedHeads`: `tenant_removal` rows, plus a `console` row
      `TENANT_STREAMS_REMOVED` whose query holds `head:acme/appointment.audit.v1:0` =
      `<seq>:<hash>` equal to the head before removal;
    - `verifyAfterRemovalWithAnOlderDigestIsIntact`: a digest signed before removal names the acme
      stream, and the verification stays intact;
    - `digestHeadBeyondTheRemovedHeadIsReported`: `REMOVED_HEAD_MISMATCH`;
    - `runtimeUserStillCannotDeleteDirectly`: `DELETE FROM audit.audit_event` as the runtime user
      gives `42501`;
    - `functionRefusesANonSlug`: `'%'`, `''` and `null`;
    - `resultIsPublished`: `{"kind":"remove-audit","service":"audit","context":"audit","status":"succeeded"}`;
    - `secondRemovalIsANoOpAndSucceeds`;
    - `commandsIgnoredWhenTenancyOff`: no listener bean.
  - `ChainVerifierIntegrationTest`: `tenantColumnTamperingIsReported` (`TENANT_MISMATCH`).
- [ ] **Step 3:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** Run `bash scripts/build-audit.sh`. Expected: `ok`, with each count at least Step 1's
  plus the new tests, and no existing test changed.
- [ ] **Step 6:** Commit `feat(audit): hash chains per tenant, removed whole with the removed heads recorded`.

### Task 12: The audit service: console per tenant, tenant export with verification (T§5.6 step 2, T§5.7)

**Files:**
- Create:
  - `AJ/console/ConsoleScope`, `AJ/console/TenantSignInCheck`;
  - `AJ/tenant/TenantExport`, `AJ/tenant/ExportDestination` (`file:` and `s3://`, reusing the digest
    S3 client settings);
  - `AJ/cli/TenantExportRun`.
- Modify:
  - `AJ/console/KeycloakRegistrations` (`tenant-<slug>` registrations), `ConsoleSecurityConfig`
    (`hasAnyRole("AUDITOR","PLATFORM-AUDITOR")`, the scope);
  - `AJ/console/AuditSearch` and `ActivitySearch` (`tenant`), `AJ/store/AuditQueries` and
    `ActivityQueries` (predicate);
  - `AJ/RunMode` (`TENANT_EXPORT`, `--elioo.audit.tenant-export=<slug>`);
  - the templates `audit.html`, `activity.html` and `layout.html` (tenant shown; the platform
    auditor's tenant field);
  - `A/README.md`, sections "Tenants" and "Tenant export";
  - `A/GO-LIVE.md`, a tenancy item;
  - `A/k8s/deployment.yaml` (`AUDIT_TENANCY_*`).
- Tests:
  - `A/src/test/java/com/elioo/audit/console/ConsoleScopeTest`;
  - extend `KeycloakRegistrationsTest`;
  - `AIT/console/TenantConsoleIntegrationTest`, `AIT/tenant/TenantExportIntegrationTest`;
  - extend `AIT/cli/RunModesIntegrationTest`.

**Interfaces (Produces):**

```java
public record ConsoleScope(String tenantId, boolean platform) {
    public static ConsoleScope of(OidcUser user, boolean tenancy);
    // tenancy off -> (null, true) and every row, as today; tenant_id claim -> (claim, false);
    // ROLE_PLATFORM-AUDITOR -> (null, true); ROLE_AUDITOR without claim -> ("-", false)
    public String effectiveTenant(String requested);  // non-platform: requested null or equal -> own tenant, else AccessDeniedException;
                                                      // platform with tenancy: requested required ("-" = no tenant, or a slug)
}
// KeycloakRegistrations.findByRegistrationId("tenant-<slug>"): tenancy on and a valid slug -> the "keycloak" registration's
//   client id, secret and scopes, issuer issuerBaseUri + realmPrefix + slug; at most 1000 kept (Caffeine); else null
// TenantSignInCheck: on registration tenant-<slug>, the ID token's tenant_id must equal <slug>, else OAuth2AuthenticationException
//   ("tenant_mismatch") and a SIGN_IN_REFUSED console row
public class TenantExport {
    public ExportedFile export(String tenantId, UUID commandId);   // zip per R5 to tenancy.exportDestination, key <slug>/<commandId>/audit-audit.zip
    public void exportTo(String tenantId, Path target);            // the run mode's local file (RunOptions.writeAtomically)
    public record ExportedFile(String location, String sha256, long bytes) {}
}
// verification.json = ChainVerifier.verifyTenant(tenantId) as {"intact":…, "streams":[{"stream","rows","firstBrokenSeq","problem"}], "verifiedAt"}
```

Every console search and CSV export runs with `scope.effectiveTenant(param)` as a `tenant_id`
predicate. The tenant is also written into the self-audit query map.

- [ ] **Step 1: Record the counts** (`bash scripts/build-audit.sh`).
- [ ] **Step 2: Write the failing tests.**
  - `ConsoleScopeTest`, one per rule above, plus `auditorAskingForAnotherTenantIsDenied`.
  - `KeycloakRegistrationsTest`:
    - `tenantRegistrationUsesTheTenantIssuer`;
    - `badSlugHasNoRegistration`;
    - `tenancyOffHasNoTenantRegistration`.
  - `TenantConsoleIntegrationTest` (`oidcLogin()` with claims):
    - `tenantAuditorSeesOnlyItsTenant`;
    - `tenantAuditorCannotWidenWithAParameter`: 403 and the refused page;
    - `platformAuditorMustPickATenant`;
    - `untenantedAuditorSeesOnlyUntenantedRows`;
    - `tenancyOffShowsEverythingAsToday`;
    - `csvExportIsScoped`;
    - `signInWithMismatchedTenantClaimRefused`.
  - `TenantExportIntegrationTest` (`file:` destination in a temp directory):
    - `exportCommandWritesTheZipAndReportsIt`: the result has the location, a sha256 equal to the
      file's, and bytes;
    - `zipHoldsRowsVerificationAndManifest`: the CSV rows are only acme's, `verification.json` says
      intact, and the manifest sha256s match;
    - `brokenChainIsExportedAsBroken`: the result is still `succeeded`, and `verification.json` says
      `intact:false`;
    - `exportNeverOverwrites`: the same command again fails with `exists`.
  - `RunModesIntegrationTest`: `tenantExportRunModeWritesAndAudits` and `tenantExportNeedsOperator`.
- [ ] **Step 3:** Run `bash scripts/build-audit.sh`. Expected: FAIL.
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** Run `bash scripts/build-audit.sh`. Expected: `ok`, and no count lost.
- [ ] **Step 6:** Commit `feat(audit): console per tenant with platform-auditor, tenant export with verification`.

### Task 13: Offboarding (T§5.6 Offboarding, R4–R6)

**Files:**
- Create:
  - `J/messaging/TenantCommand`, `CommandResult`, `CommandResultListener`, `TenantCommands` (outbox
    writer for `platform.tenant-command.v1`);
  - `J/lifecycle/ExportStep` ("export"), `HandoverStep`, `GraceStep`, `MarkRemovedStep`,
    `AuditRemovalStep` (both "delete-audit-…" names);
  - register `DropDatabaseStep`, `DeleteIdentityStep` and `DeleteFlagsStep`.
- Modify `J/api/LifecycleController`: `POST /api/tenants/{id}/handover` `{note: 0..500}`. It is 409
  unless the `handover` step is waiting. It sets `handed_over_at` and `handed_over_by`, then
  `StepStore.wake`.
- Test: `IT/lifecycle/OffboardingFlowIntegrationTest`. It uses Postgres ×2 and Kafka, with
  `@MockitoBean KeycloakAdmin, OverlayRunner, FlagsClient`, and a mutable `Clock` bean.

**Interfaces (Produces):**

```java
public record TenantCommand(UUID commandId, String tenantId, String kind, Instant at) { public static final String TOPIC = "platform.tenant-command.v1"; }
public record CommandResult(UUID commandId, String tenantId, String kind, String service, String context, String status,
        String location, String sha256, Long bytes, String error, Instant at) { public static CommandResult parse(String json); }
public class TenantCommands { public UUID send(String tenantId, String kind); }   // outbox, key slug, headers ce_* + tenant-id
public class CommandResultListener { public void onResult(ConsumerRecord<String, String> r); }  // insert into command_result; unknown -> skipped like R3
// ExportStep: !exportRequired -> Skipped("export not required"); per attempt send("export") (detail {"commandId","attempt"});
//   expected = each placement context's services + ("audit","audit") when audit.enabled; any failed -> StepFailed; all -> Done;
//   timeout exportTimeout -> StepFailed("timed out waiting for: …")
// HandoverStep: !exportRequired -> Skipped; handedOverAt set -> Done; else Waiting(now + stepPoll, "waiting for hand-over")
// GraceStep: Waiting until offboarding.removalDue(offboardingStartedAt) (and handedOverAt != null when exportRequired)
// AuditRemovalStep("delete-audit-with-data"): audit off or retention is a period -> Skipped; else send("remove-audit"), wait for audit's result
// AuditRemovalStep("delete-audit-after-retention"): audit off or with-data -> Skipped; Waiting until removedAt + period; then as above
// MarkRemovedStep: moveTo(REMOVED), removed_at = now, publish
```

- [ ] **Step 1: Write the failing tests** (`OffboardingFlowIntegrationTest`).
  - `offboardRefusesTheTenantAtOnce`: the topic says `offboarding` right after the API call.
  - `exportCommandGoesOutAndResultsAreListed`:
    - one command per attempt on `platform.tenant-command.v1`;
    - the test answers from `appointment/clinic` and `audit/audit`;
    - the detail lists both locations and sha256s.
  - `failedExportStopsWithTheServiceNamed`, and `retrySendsANewCommandId`.
  - `nothingIsRemovedBeforeHandOver`: the clock is past the grace period, and `drop-database` is still
    pending.
  - `removalWaitsForTheGracePeriod`: 89 days in, it waits. At 90 days it drops the schema, deletes
    identity and flags, removes the audit (`remove-audit` sent), then `removed` is on the topic, in that
    order.
  - `dataRetentionLongerThanGraceDelaysRemoval`: `dataRetentionDays=120`.
  - `auditRetentionPeriodRemovesAuditAfterRemoved`: `P1Y`. The tenant is `removed` with its audit
    kept, and `remove-audit` is sent a year after `removedAt`.
  - `noExportRequiredSkipsExportAndHandover`.
  - `offboardingFromFailedProvisioningCleansUp`: an identity failure, then offboard. The steps that
    find nothing are no-ops.
  - `removedRecordIsKeptAsProof`: GET answers `removed` with `removedAt`; the context database has no
    `t_acme`.
  - `handoverIs409WhenNotWaiting`.
  - `commandMatchesTheContractSchema`: each command on the topic validates against plan 1's
    `tenancy/platform.tenant-command.v1.schema.json`; `CommandResult.parse` validates against
    `platform.tenant-command-result.v1.schema.json` and refuses an invalid one as R3 does.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): offboarding with exports, hand-over, grace and complete removal`.

### Task 14: The registry console (T§5.5 "its console", T§7 layout)

**Files:**
- Create:
  - `J/console/ConsoleController`, `KeycloakRegistrations` (the audit service's lazy registration,
    `REGISTRY_OIDC_ISSUER_URI`, client `REGISTRY_CONSOLE_CLIENT_ID`);
  - templates `layout.html`, `tenants.html`, `tenant.html`, `new.html`.
- Modify `J/config/SecurityConfig`: a console chain with `oauth2Login`,
  `hasRole("PLATFORM-ADMIN")`, CSRF on, session idle `REGISTRY_SESSION_IDLE` (30m), cookie `HttpOnly`,
  `Secure` (`REGISTRY_COOKIE_SECURE`) and `SameSite=Strict`, frame denial, `nosniff`, and a strict CSP.
- Test: `IT/console/ConsoleIntegrationTest`.

**Pages:**
- `/tenants`: a table of id, name, modes, status, the current step and its state, and `updatedAt`, with
  a status filter.
- `/tenants/new`: the form for `NewTenantRequest`. It posts through `TenantChange.create`; violations
  are shown per field.
- `/tenants/{id}`:
  - the record and the steps table (process, step, state, attempt, error, waiting reason, times);
  - exports: service, context, status, location, size, sha256;
  - the history;
  - buttons, each a POST with CSRF and shown only when allowed: Retry, Suspend (reason), Resume,
    Offboard (typed confirmation of the id), Confirm hand-over (note), Issue API credential, Reset first
    admin password.
  - A credential or password is shown once, in the response page only, with `Cache-Control: no-store`.

- [ ] **Step 1: Write the failing tests** (`ConsoleIntegrationTest`, `oidcLogin()` with
  `realm_access.roles`):
  - `anonymousIsRedirectedToSignIn`;
  - `withoutPlatformAdminIs403`;
  - `listFiltersByStatus`;
  - `createFormShowsViolationsPerField`;
  - `detailShowsFailedStepWithError`;
  - `retryButtonOnlyWhenAStepFailed`;
  - `offboardNeedsTheTypedId`;
  - `credentialPageIsNoStoreAndNotInHistory`: the history row says `CREDENTIAL_ISSUED`, with no secret;
  - `postWithoutCsrfIs403`;
  - `valuesAreHtmlEscaped`: a name `<script>`.
- [ ] **Step 2:** Run the build script. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the build script. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(tenant-registry): console for platform admins`.

### Task 15: Image, compose, Kubernetes, README, GO-LIVE and the `--up` smoke

**Files:**
- Create `P/Dockerfile`: the flags server's two stages, plus:
  - in the run stage, `apt-get install -y --no-install-recommends jq` (bash is in the base);
  - `COPY --from=quay.io/keycloak/keycloak:26.8.2 /opt/keycloak/bin/kcadm.sh /opt/kcadm/bin/`;
  - the same for `/opt/keycloak/bin/client/` into `/opt/kcadm/bin/client/`;
  - `COPY overlay/ /opt/overlay/`;
  - `KCADM=/opt/kcadm/bin/kcadm.sh`;
  - `elioo.tenant-registry.keycloak.overlay-dir=/opt/overlay`.
- Create `P/.dockerignore` and `P/compose.yml`:
  - `registry-postgres`;
  - `context-postgres`: plan 1's `bootstrap.sql` rendered for `appointment` (the build script puts it
    in the copy's `compose/`), then `docker/context-db-bootstrap.sql`;
  - `kafka` (`apache/kafka:4.2.2`), and topic creation through `S/platform/kafka/compose/create-topics.sh`;
  - `keycloak` (`start-dev`);
  - `registry-migrate` (one-shot) and `registry`.
- Create `P/k8s/`:
  - `deployment.yaml`: `replicas: 1`, `Recreate`, runtime DB user only, every secret by
    `secretKeyRef`, `REGISTRY_CONFIG=/config/tenant-registry.yaml` from `configmap.yaml`, and the
    overlay env file from the same ConfigMap;
  - `service.yaml`, `ingress-internal.yaml`;
  - `networkpolicy.yaml`: ingress from the internal ingress only; egress to its database, the context
    databases, Kafka, Keycloak and the flags server;
  - `migrate-job.yaml`, `configmap.yaml`.
- Create `P/README.md`. Sections: what it does, the record, the processes and their steps, the API
  (with `curl` examples, at least the calls plan 3's smoke uses: the `platform-admin` token, create,
  `GET /api/tenants/{id}` and its `data.status`, suspend, offboard, and `PATCH` of the offboarding policy),
  identity per mode, the database bootstrap (I5) and roles, the export protocol
  (R4, R5), configuration (every property and environment variable), running it locally, and "What the
  registry never stores".
- Create `P/GO-LIVE.md`, in order:
  - the database users, and `tenant_provisioner` in every context database;
  - the Keycloak admin account (master realm, `create-realm`, plus `realm-admin` of the shared realm),
    and the shared gateway and audit-console secrets, with their rotation;
  - the `REGISTRY_CONSOLE_*` overlay values, with `platform-admin` given to named people only;
  - topics and users, the flags tenant token, and the export bucket (writable by each service's
    writer only);
  - the migrate job, then one replica.
- Modify `scripts/build-tenant-registry.sh`:
  - `--image [TAG]` (default `elioo-tenant-registry:local`), with the 5 GB check as in `build-audit.sh`;
  - `--up`, running `tests/tenant-registry/up.sh` in compose project
    `elioo-tenant-registry-smoke`, removed at the end.
- Create `tests/tenant-registry/up.sh`. It prints `== <step>` lines and fails with `FAIL <step>`. The
  steps:
  1. Bring the stack up, and the shared realm `demo` through the overlay with `TENANCY=shared-realm`
     and `REGISTRY_CONSOLE_*`.
  2. A `platform-admin` token for an admin user, made through the admin API.
  3. `POST /api/tenants` for `smoke-a` (`realm`, `api-client`) gives 201.
  4. The step state reaches `migrate` waiting.
  5. A `succeeded` report from `appointment/clinic`, sent with `kafka-console-producer.sh` in the Kafka
     container. Then the tenant is `active`.
  6. `POST …/credential` returns a secret. A client-credentials token from `t-smoke-a` holds
     `tenant_id=smoke-a`.
  7. Suspend, then `platform.tenant.v1`'s last record for `smoke-a` says `suspended`.
  8. Offboard with `exportRequired=false` and `graceDays=0` (set by PATCH before offboarding). Then it
     is `removed`; `t_smoke_a` is gone from the context database, and realm `t-smoke-a` gives 404.
- Modify `scripts/check-skill.sh`: `check_platform_tenant_registry` gains the k8s rules and the README
  phrases `platform-admin`, `tenant_provisioner`, `platform.tenant.v1` and `platform.tenant-command.v1`.

- [ ] **Step 1:** Write `up.sh`, and run `bash scripts/build-tenant-registry.sh --up`. Expected:
  `FAIL tenant-registry: the smoke failed` (no image yet).
- [ ] **Step 2:** Write the Dockerfile, compose, k8s files, README and GO-LIVE.
- [ ] **Step 3:** Run `bash scripts/build-tenant-registry.sh --up`. Expected: `ok   tenant-registry --up`.
  Then run `bash scripts/check-skill.sh platform`. Expected: `ok`. Check the disk before the run.
- [ ] **Step 4:** Commit `feat(tenant-registry): image with the overlay and kcadm, compose, k8s, README, GO-LIVE, smoke`.

### Task 16: Keycloak at 100 and 300 realms (T§6a, R15), and the guide

**Files:**
- Create `scripts/measure-keycloak-realms.sh [--counts 100,300] [--probes 5] [--keep]`:
  - bash 3.2; needs docker, curl and jq; checks 5 GB free first;
  - log in `build/keycloak-logs/scale-*.log`, results in `build/keycloak-logs/realm-scale.md`.
- Create:
  - `tests/keycloak/scale.compose.yml`: an override of `K/compose.yml` with keycloak
    `command: ["start", "--http-enabled=true", "--hostname-strict=false"]`, `KC_METRICS_ENABLED=true`
    and `mem_limit: 2g`;
  - `tests/keycloak/realm-template.jq`: it turns a partial export into a new realm's JSON (name, ids
    removed, the `tenant_id` mapper value replaced).
- Modify the "How many realms" and "The tenant registry" subsections of `S/guide/18-tenancy.md` (plan 1
  Task 23 creates §18 with both headings; this task fills them).

What the script does:
1. Bring up Postgres and Keycloak in production mode (the override). Run the overlay with
   `--create-realm` for `t-seed` (`TENANCY=tenant-realm`), and take a partial export of it with clients
   and roles.
2. For each count `N` (in order, growing):
   - create realms up to `N` from the template through `POST /admin/realms`;
   - provisioning: time `--probes` real overlay runs (`--create-realm` on fresh `t-probe-<k>`), with the
     median and the maximum in seconds; kcadm is extracted locally, as in Task 7;
   - start-up: `docker compose restart keycloak` 3 times, timing until `/health/ready` on port 9000 is
     200; the median;
   - memory: after the restart, GET each realm's `/.well-known/openid-configuration` once to load it,
     then `docker stats --no-stream` memory and `jvm_memory_used_bytes{area="heap"}` from `/metrics`.
3. Write the table `| realms | start-up s | memory MiB | heap MiB | provision median s | provision max s |`
   with the date, the Keycloak version and the machine (CPU count, Docker memory).
4. Print `ok   keycloak realms=<N> startup=<s>s memory=<MiB>MiB provision=<s>s` per count, and
   `ceiling <n>` per R15.
5. Tear down unless `--keep`.

- [ ] **Step 1:** Run `bash scripts/measure-keycloak-realms.sh --counts 5 --probes 1` (a dry
  rehearsal). Expected: one `ok   keycloak realms=5 …` line and a `realm-scale.md` with one row.
- [ ] **Step 2:** Run `bash scripts/measure-keycloak-realms.sh`. It takes up to 2 hours; run it in the
  background and wait for its exit. Expected: two `ok` lines and a `ceiling` line.
- [ ] **Step 3:** Run `git merge feat/tenancy-analytics` first: plan 1 Task 23 creates §18 with the empty
  subsections "The tenant registry" and "How many realms". If §18 is not there yet, keep the table in
  `build/keycloak-logs/realm-scale.md` and write the subsection in Task 17 after its Step 1 merge. Write the
  guide subsection "How many realms":
  - the measured table, copied from `realm-scale.md`, with its date, Keycloak version and machine;
  - the rule as R15 states it;
  - the ceiling sentence: "One Keycloak holds up to `<ceiling>` tenant realms in this measurement.
    Above that, put the smaller tenants in `organization` mode";
  - how to re-measure: the script.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 5:** Commit `docs(guide): Keycloak realm ceiling measured at 100 and 300 realms`.

### Task 17: Final verification and merge back into `feat/tenancy-analytics`

- [ ] **Step 1:** Run `git merge feat/tenancy-analytics` into `feat/tenant-registry`. Then run
  `bash scripts/check-skill.sh platform`. For each `kit drift in …` line, re-copy that kit file
  rendered with `P/kit-values.env`. If plan 1 changed `provision-tenant.sql`, bring
  `DatabaseProvisioner` level with it.
- [ ] **Step 2: Run everything, and report every count:**
  - `bash scripts/check-skill.sh all`;
  - `bash scripts/build-tenant-registry.sh` and `--up`;
  - `bash scripts/build-audit.sh` and `--up` (both demos, untenanted: backward compatibility);
  - `bash scripts/build-flags-server.sh` and `--up`;
  - `bash scripts/build-keycloak-overlay.sh`;
  - `bash S/platform/kafka/check-manifests.sh`.

  Check the disk before each Docker run.
- [ ] **Step 3:** Run a whole-branch review against T§5.5–T§5.7 (the rows in scope), T§6a and the
  rulings, with superpowers:requesting-code-review. Fix what it finds and commit each fix.
- [ ] **Step 4:** Merge: `git checkout feat/tenancy-analytics && git merge --no-ff feat/tenant-registry -m "Merge feat/tenant-registry: tenant registry and platform tenancy (P51 plan 2)"`,
  with the attribution line in the message. Rerun `bash scripts/check-skill.sh all` on the merge.
  Never push.

---

## Self-review (done while writing)

- **Spec coverage:**

  | Spec | Task |
  |---|---|
  | T§5.5 record, own DB, internal only, `platform-admin` | Tasks 1, 2, 3 and 15 |
  | T§5.5 publishing `platform.tenant.v1` compacted | Task 2 (topic and event), R1, R2 |
  | T§5.5 readiness | plan 1 (the consumers) |
  | T§5.6 provisioning 1–5, resumable | Tasks 4, 5, 7, 8 and 10 |
  | T§5.6 suspension | Task 3 |
  | T§5.6 offboarding 1–4 | Tasks 11–13 |
  | T§5.4 migrator reports, suspend on failure | Task 8, R3 |
  | T§5.7 Keycloak overlay | Task 6 |
  | T§5.7 Flags | Tasks 9 and 10 |
  | T§5.7 Audit: chain per tenant, removal with heads | Task 11 |
  | T§5.7 Audit: console per tenant, auditor and platform auditor | Task 12 |
  | T§5.7 Audit: retention after exit | Task 13, R6 |
  | T§6 "registry is down" (read models keep working) | the consumers'; "an offboarding step fails" in Tasks 4 and 13 |
  | T§6a realms | Task 16 |
  | T§7 export format, console layout, step order | R5, Task 14, `Processes` |
  | T§7 placement move runbook | the Task 3 endpoint and the README |
- **Types:** these are used with the same names and signatures across tasks: `Slug.schema` and
  `role`; `TenantChange.moveTo`; `StepStore.begin`, `finish`, `fail`, `retry` and `wake`;
  `StepResult.Done`, `Waiting` and `Skipped`; `TenantEvents.published`; `TenantCommands.send`;
  `OverlayRequest`; and `KeycloakAdmin.ensureOrganization` and `ensureUser`.
- **Review Focus:** each item has its test in its owner task (1: Task 2; 2: Tasks 1 and 2; 3: Tasks 5
  and 7; 4: Task 8; 5: Task 9).
- **Gaps left to other plans, on purpose:**
  - the kit's override evaluation (I4);
  - the services' export mode (I3);
  - the gateway's use of hosts, realms and clients (I8);
  - the service users' ACLs (I9).
