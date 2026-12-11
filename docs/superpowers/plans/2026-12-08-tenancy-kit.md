# Tenancy in the kit (P51, plan 1 of 4) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A service on either stack can serve hundreds of tenants, each in its own Postgres schema,
with no tenant code in its use cases. A query that forgets the tenant fails instead of reading
another tenant's rows. With the layer absent, everything behaves as it does today.

**Architecture:**
- **Base kit.** `Caller` gains `tenantId`, read only from the verified token's `tenant_id` claim.
  `TenantContext` holds the request's or the record's tenant. It is a thread-local on servlet, and on
  reactive the Reactor context plus a thread-local. Cache keys, idempotency, flags, logs, spans and
  baggage read the tenant from there. The `migrate` run mode, `--elioo.migrate=deploy`, also lives in
  the base kit, so it works without tenancy.
- **Tenancy layer.** `kit/common/tenancy/` and `kit/<stack>/tenancy/`, package `core/tenancy/`, an
  opt-in layer like messaging, which it needs. It holds:
  - an in-memory tenant directory read from `platform.tenant.v1`;
  - request admission;
  - one pool per database, behind a routing `DataSource` or `ConnectionFactory`;
  - a transaction manager that runs `SET LOCAL search_path / ROLE / app.tenant` first in every
    transaction;
  - the changelog split into `tenant/`, `ref/` and `platform/`;
  - the migrator across tenant schemas (deploy and watch), reporting on
    `platform.tenant-migration.v1`, with `MigrationStep` hooks run before a result is reported;
  - the tenant export (`--elioo.export=<slug>`, and `export` commands answered in watch mode);
  - identity-only tenancy, `elioo.tenancy.isolation=rls`, for a service whose rows are isolated by
    row-level security instead of schemas (plan 4's analytics service);
  - the Kafka tenant header and key.
- **Database.** Isolation is enforced by the database. The pool's login `app_<service>` defaults to
  the empty schema `no_tenant`. It holds the tenant roles `WITH INHERIT FALSE, SET TRUE`, so it can
  only act through `SET ROLE`.

**Tech Stack:** Java 25, Spring Boot 4.1.3 (WebFlux + R2DBC, MVC + Spring Data JDBC on virtual
threads), Spring Security resource server, Spring Kafka (Boot-managed), Liquibase (Boot-managed),
HikariCP and r2dbc-pool, Micrometer Tracing (OTel bridge), Testcontainers 2.0.5 with
`postgres:17-alpine` and `apache/kafka:4.2.2`, ArchUnit 1.5.1, `com.networknt:json-schema-validator`
(version fixed in Task 1), Gradle 9.9.2. The harness is `scripts/build-sample.sh`.

**Spec:** `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md` (approved 2026-12-08), cited as
"T§". Shared names: `docs/superpowers/plans/2026-12-08-tenancy-analytics-contract.md`, cited as
"contract". Read both first. If this plan and the contract disagree, the contract wins. If the
contract and the spec disagree, the spec wins, and this plan says so under "Ruling". `S` below is
`skills/elioo-java-style`. "§N" alone means `S/guide/NN-*.md`.

**Not this plan (contract):** `platform/tenant-registry` and per-tenant flags in the flags server
(plan 2); gateway modes and the demos (plan 3); analytics, which adds publication work to the
migrator (plan 4). This plan leaves the gateway's `error-codes.txt` alone.

## Global Constraints

- Branch `feat/tenancy-analytics` from `main`, worktree `../hjss-worktrees/tenancy-analytics` (Task 1). Never push.
  Every commit message ends with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- **Disk:** controllers stop if free disk drops under 5 GB (`df -h .` before each task; about 7 GB were free when
  this was written). Run `docker system prune -f` only when the user says so.
- **Opt-in** (contract, T§5.8): a service without `kit/*/tenancy/` behaves byte for byte as today.
  `elioo.tenancy.enabled` defaults to `false`; the layer's `tenancy.properties` sets it to `true`.
- **Green after every task:** `bash scripts/build-sample.sh` and `--stack servlet`, both stacks with `--tenancy`
  (from Task 1), and `bash scripts/check-skill.sh all`. Each task's tests, and every earlier task's, pass on both stacks.
- Names (contract): slug `[a-z][a-z0-9-]{1,30}`, immutable; schema `t_<slug>` (`-` → `_`); roles
  `t_<slug>__<context>_rw|_ro`; logins `app_<service>`, `migrator_<service>`; roles `tenant_owner`, `ref_writer`;
  schemas `no_tenant`, `ref`, `platform`.
- First statements of a tenant transaction, exactly:
  `SET LOCAL search_path TO t_<slug>, ref; SET LOCAL ROLE t_<slug>__<context>_rw|_ro; SET LOCAL app.tenant = '<slug>';`
- Grants: `GRANT t_x__c_rw, t_x__c_ro TO app_<service> WITH INHERIT FALSE, SET TRUE`. Postgres minimum 17;
  images are `postgres:17-alpine`, Testcontainers included.
- Claims `tenant_id` and `tenant_mode` (`realm`, `organization`, `api-client`). Header `X-Subject-Ref`
  `[A-Za-z0-9._-]{1,128}` becomes `userId = ref:<id>`.
- Errors: `TENANT_NOT_READY` 503 with `Retry-After: 5`; `TENANT_SUSPENDED` 403; `TENANT_MODE_MISMATCH` 403;
  a tenant route with no tenant stays 401 `AUTH_REQUIRED`.
- Kafka: header `tenant-id`, key `<slug>:<id>`; a tenancy consumer sends a record without a tenant to the DLT.
  `platform.tenant.v1`, `platform.tenant-migration.v1`, `platform.tenant-command.v1` and
  `platform.tenant-command-result.v1` carry the contract's value shapes. Plan 2 creates the four topic manifests;
  this plan creates none.
- Readiness: the indicator `tenantRegistry` keeps the service unready until `platform.tenant.v1` has been read to
  the end once. Run mode: `--elioo.migrate=deploy` applies the changelogs and exits; `--elioo.migrate=watch`
  does the same, then stays up for new tenants (tenancy only).
- Telemetry: log field `tenantId`, span attribute `tenant.id`, baggage `tenantId` (for logging, never trusted);
  a `tenant` metric tag only on allowlisted meters.
- Everything lands on both stacks, with the same test names. Fixed skill decisions hold: §4/§5 layering, §7
  logging (D17, P32: no payloads, no exception messages), §8 errors, the §9 pool rule (P36), D20 (failing test first).
- Never write an employer, company, client or product name into a file. Example tenants are `alpha`, `beta`,
  `gamma`, `delta`, `omega` and `north-clinic`. Never open anything under `tests/behaviour/`.

## Review Focus

1. **A slug with a dash** (`north-clinic`). Expected:
   - schema `t_north_clinic` and role `t_north_clinic__meds_rw`;
   - `app.tenant = 'north-clinic'`, so row-level security on `platform` rows still matches
     `tenant_id = 'north-clinic'`;
   - Kafka key `north-clinic:<id>`.

   Test: Task 10/11 `slugWithDashUsesUnderscoreSchemaAndDashedTenant`.
2. **A reactive chain that changes threads inside a tenant transaction** (`publishOn(boundedElastic)`,
   a WebClient call between two statements). Expected: the second statement still runs as the
   tenant's role in its schema, because the tenant rides the Reactor context, not the thread (Task 11,
   `tenantSurvivesThreadHopInsideTransaction`).
3. **A context name long enough to push a role name past Postgres's 63-byte limit.** Postgres
   truncates silently, so two tenants' roles could collide. Expected: start-up refuses an
   `elioo.tenancy.context` longer than 25 characters (31 + 2 + 2 + 25 + 3 = 63) (Task 5,
   `contextLongerThan25IsRefused`).
4. **A token that carries `tenant_id` in a service without tenancy.** Expected: `Caller.tenantId` is
   `null`, no `tenantId` log field is written, and the request behaves as today (Task 2,
   `tenantClaimIgnoredWhenTenancyOff`).
5. **The migrator in watch mode restarts and replays the compacted topic**, so it sees every
   `provisioning` record again. Expected: each schema's Liquibase run is a no-op, the result
   `succeeded` is reported again, and no schema is touched twice at once (Task 15,
   `watchReplayIsIdempotent`).

## Rulings (decisions the spec leaves to the builder, or conflicts it settles)

- **R1. Transaction hook** (T§7). Each stack overrides `prepareTransactionalConnection(Connection,
  TransactionDefinition)`: `TenantJdbcTransactionManager extends JdbcTransactionManager` and
  `TenantR2dbcTransactionManager extends R2dbcTransactionManager`. The read-only flag comes from the definition,
  so R2DBC's `_ro` switch is kit code.
- **R2. The placement read model is in memory** (`TenantDirectory`), not a `*_view` table. It is rebuilt at
  each start from `platform.tenant.v1`, read from the beginning by a group-less consumer assigned every
  partition: it must exist before any tenant transaction, and it holds hundreds of records. A second source,
  `elioo.tenancy.directory.source=file`, reads the same records from JSON, for tests and local runs.
- **R3. An unknown tenant in a service is 503 `TENANT_NOT_READY`** (T§6; the contract's split: unknown is 401
  at the gateway, 503 in a service). A service cannot tell unknown from not-yet-read, and the gateway has
  already refused the unknown. The same holds for a realm issuer under `issuer-base` whose realm the directory
  does not hold yet (Task 7). `removed` is 401 `AUTH_REQUIRED`.
- **R4. Tenant and platform routes:** `elioo.tenancy.tenant-routes` (default `/api/**`) and
  `elioo.tenancy.platform-routes` (default empty), path patterns matched against route patterns. `RouteRoleCheck`
  refuses an `/api` route in neither list or in both, a `public` route that is a tenant route (no token, so no
  tenant), and a platform pattern that matches no route. A platform route never binds a tenant.
- **R5. Service tokens carry no tenant.** A token holding `elioo.security.service-role` (P42) is 401 on tenant
  routes. Services call each other's tenant routes with the user's own token relayed; a service token reaches
  platform routes only. Tenant baggage is never trusted, even from a service token.
- **R6. Liquibase at start-up.** Without tenancy the kit keeps it: `spring.liquibase.enabled=${LIQUIBASE_AT_STARTUP:true}`
  (a deployment that uses the migrator sets `false`). With tenancy, `tenancy.properties` sets `false` and start-up
  refuses `true`. The migrator runs Liquibase itself (`ChangelogRunner`), never through Boot's auto-configuration.
- **R7. Migrate parallelism and report** (T§7). `elioo.migrate.parallelism` (default from Task 22; 4 until then).
  One INFO line per schema: `Migrated: tenant=<slug>, context=<c>, database=<alias>, status=<succeeded|failed>,
  changesets=<n>, ms=<n>`; last line `Migrate deploy: schemas=<n>, succeeded=<n>, failed=<n>, ms=<n>`. Exit 0 when
  nothing failed; 1 when a schema failed or the directory did not catch up within `elioo.migrate.directory-timeout`
  (60 s); 2 on a usage error (`watch` without tenancy, an unknown value). `error` is the exception's simple class
  name, never its message (D17).
- **R8. Watch migrates a tenant** when its record arrives as `provisioning`, or when its placement for this context
  differs from the last one this process saw. It never touches `removed`.
- **R9. Infrastructure tables.** `platform.outbox_event` and `platform.idempotency_key` carry
  `tenant_id text NOT NULL DEFAULT current_setting('app.tenant')`: writers never name it, and outside a tenant
  transaction the default raises (fail closed). RLS has two policies: `tenant_rows TO tenant_platform`
  (`USING`/`WITH CHECK tenant_id = current_setting('app.tenant', true)`) and `service_jobs TO app_<service> USING (true)`
  for the relay and cleanup jobs. Tenant roles reach these tables through a new inheriting cluster role,
  `tenant_platform` (`INSERT` on the outbox; `SELECT, INSERT, UPDATE` on idempotency keys, which claim, replay and
  complete need), and read `ref` through a new role `ref_reader`. Kit jobs on `platform` tables (relay, outbox
  housekeeping, idempotency purge) run once per database alias.
- **R10. Idempotency key** `(tenant_id, scope, idem_key)` in `platform.idempotency_key` (T§5.4 and the contract's
  `platform` list; T§5.7's "a tenant table" read as "keyed by tenant"). The scope stays the caller's subject.
- **R11. Per-tenant flag override (client):** ff4j property `tenant.<slug>.<feature>` = `true|false` overrides the
  global state for that tenant's callers. Plan 2's flags server writes these properties.
- **R12. Reads under tenancy.** Plain templates keep today's text. Under tenancy every public method of an
  application service is `@Transactional` (`readOnly = true` for reads), enforced by ArchUnit
  `tenant_use_cases_are_transactional`; `tests/sample/tenancy/apply.sh` annotates the sample slice.
- **R13. REMOVES and REPLACES.** The layer may delete the kit files listed in `kit/common/tenancy/REMOVES` and
  overwrite those in `kit/common/tenancy/REPLACES`: the only exceptions to "a layer never replaces a kit file".
  Neither list is copied.
- **R14. Test seam.** A tenancy service's slice tests reach tenant schemas through `integration/TestTenancy.java`:
  the base kit's is inert, the layer replaces it (R13), and `TestJwts` and `AbstractIntegrationTest` call it.
- **R15. Context:** `elioo.tenancy.context` defaults to `{{schema}}` and matches `^[a-z][a-z0-9_]{0,24}$`.
- **R16. X-Subject-Ref** with an `api-client` token: a malformed header is 400 `FIELD_INVALID` ("Invalid header:
  X-Subject-Ref"); no header means the caller is the client itself.
- **R17. JSON Schemas** set `additionalProperties: false` on every object (the registry's output must match
  exactly); the kit's own parser ignores unknown fields; a `null` value on `platform.tenant.v1` is ignored with one
  WARN (the registry never tombstones).
- **R18. Postgres:** the spec's "16+" is the grant feature's floor; the kit's floor is 17 (contract).
- **R19. `MigrationStep`** (plan 4 consumes it for the CDC publication). Every `MigrationStep` bean runs in
  `@Order` order, on the migrator's own connection (as `migrator_<service>`, no `SET ROLE`):
  `afterDatabase(con, alias)` after a database's changelogs (`main` without tenancy; each alias after
  `ref/` and `platform/` with tenancy), and `afterTenantSchema(con, tenantId, schema)` after each tenant
  schema's changelog, in deploy and watch, **before** that result is reported. A step that throws makes the
  schema's result `failed` with the exception's simple class name (R7), and a failing `afterDatabase` exits 1.
- **R20. Identity-only tenancy, `elioo.tenancy.isolation=rls`** (default `schema`). It is a kit-wide switch, so
  this plan owns it (Task 16): the directory, readiness, admission, `Caller.tenantId`, realm issuers and the
  Kafka header stay; the placement routing, the tenant transaction manager, `TenantMigrationPlan`, the
  placement check in admission and the `platform`/outbox checks of `TenancyStartupCheck` are absent. The
  service sets its own `SET LOCAL app.tenant` (plan 4 R18).
- **R21. Tenant export** (plan 2 R4–R5, T§5.6 step 2). `--elioo.export=<slug> [--elioo.export.out=<dest>]` is a
  one-shot run mode; watch mode answers `kind:"export"` on `platform.tenant-command.v1` and replies on
  `platform.tenant-command-result.v1`. Destination `ELIOO_EXPORT_DESTINATION` (`file:/dir` or
  `s3://bucket/prefix`), object `<slug>/<commandId>/<service>-<context>.zip` with `manifest.json` and one
  `<table>.csv` per tenant table (Task 17). `kind:"remove-audit"` is ignored. Dropping a tenant's schemas and
  roles is the registry's (plan 2 `DropDatabaseStep`), not the services'.
- **R22. Watch readiness.** Watch mode has no web server, so it touches `elioo.migrate.ready-file` (default
  `/tmp/elioo-migrate.ready`) once its deploy phase succeeded; compose and Kubernetes probe it with
  `test -f` (plan 3's demo migrators).

---

### Task 1: Branch, Postgres 17, the tenancy layer's skeleton, the event schemas, `--tenancy`

**Files:**
- Worktree:
  `git worktree add ../hjss-worktrees/tenancy-analytics -b feat/tenancy-analytics main`. Then
  `git merge --no-ff docs/tenancy-design`, which brings both specs, the contract and the four plans.
  If any plan is not committed on `docs/tenancy-design`, stop and ask.
- Postgres 16 → 17 (`postgres:16-alpine` → `postgres:17-alpine`):
  - `S/kit/{reactive,servlet}/src/integrationTest/java/{{rootPath}}/integration/AbstractIntegrationTest.java`;
  - `S/kit/common/src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java`;
  - `demo/services/{appointment,reporting}/src/integrationTest/.../{AbstractIntegrationTest,LiquibaseMigrationTest}.java`;
  - the same four files under `demo-servlet/`.
- Create in `S/kit/common/tenancy/`:
  - `gradle/tenancy.gradle`:
    `dependencies { testImplementation catalog.findLibrary('json-schema-validator').get() }`, with
    the catalog found by name as `messaging.gradle` does;
  - `src/main/resources/tenancy.properties`, holding only `elioo.tenancy.enabled=true` and a header
    comment for now;
  - `REMOVES` and `REPLACES`, empty;
  - `src/test/resources/tenancy/platform.tenant.v1.schema.json`;
  - `src/test/resources/tenancy/platform.tenant-migration.v1.schema.json`;
  - `src/test/resources/tenancy/platform.tenant-command.v1.schema.json`;
  - `src/test/resources/tenancy/platform.tenant-command-result.v1.schema.json`;
  - `src/test/resources/tenancy/examples/{tenant-active,tenant-removed,migration-succeeded,migration-failed,command-export,result-export-succeeded,result-export-failed}.json`;
  - `src/test/java/{{rootPath}}/core/tenancy/TenantEventSchemasTest.java`.
- Modify `S/kit/common/gradle/libs.versions.toml`: add the version `json-schema-validator` and the
  library `json-schema-validator = { module = "com.networknt:json-schema-validator", version.ref = "json-schema-validator" }`.
  §2's catalog block in `S/guide/02-gradle.md` mirrors it.
- Modify `scripts/build-sample.sh`: the modifier `--tenancy`. It implies `--messaging` and goes with the default
  mode, `--kit-only`, `--violation` and `--audit`; log suffix `-messaging[-audit]-tenancy`, ok line `…+messaging+tenancy`.
  It lays down `kit/common/tenancy/` then `kit/<stack>/tenancy/` (prefix stripped); a path in `REPLACES` may overwrite,
  any other existing path fails `kit <layer>/tenancy/<rel> would replace a kit file`; it deletes every `REMOVES` path
  and copies neither list. It appends `apply from: rootProject.file('gradle/tenancy.gradle')` to `$SVC/build.gradle`
  and rewrites messaging's `spring.config.import=` line to
  `spring.config.import=classpath:messaging.properties,classpath:tenancy.properties` (a second line would override
  the first). After messaging's and audit's `apply.sh` it runs `tests/sample/tenancy/apply.sh` if present (Task 13).
  Without the modifier every `tenancy/` path is skipped; a violation fixture holding a file `TENANCY` turns it on.
- Modify `scripts/check-skill.sh`:
  - add `KIT_COMMON_TENANCY_FILES`, `KIT_REACTIVE_TENANCY_FILES` and `KIT_SERVLET_TENANCY_FILES`,
    checked like the messaging lists;
  - every path in `REMOVES`/`REPLACES` must exist in the kit;
  - add `kit/common/tenancy/src/main/resources/db` to the changeset `find`.

**Interfaces (Produces):**
- The four schema files, at the paths the contract fixes. Plan 2 tests the registry's output (tenant
  records, commands) and reads reports and results against them; plan 3's gateway copies the tenant schema.
- The catalog alias `json-schema-validator`.
- The harness modifier `--tenancy`.

Schema content (contract, Kafka), every field required, every object `additionalProperties: false`:
`id` `^[a-z][a-z0-9-]{1,30}$`; `status` `provisioning|active|suspended|offboarding|removed`; `modes` `minItems: 1`,
unique, each `realm|organization|api-client`; `identity` `{realm: string|null, organizationId: string|null,
clientIds: string[]}`; `hosts` hostnames; `placements` keys `^[a-z][a-z0-9_]{0,24}$`, each `{database:
^[a-z][a-z0-9-]{0,30}$, schema: ^t_[a-z][a-z0-9_]{1,30}$}`; `offboarding` `exportRequired` boolean, `graceDays` and
`dataRetentionDays` ≥ 0, `auditRetention` `with-data` or `^P(\d+Y)?(\d+M)?(\d+D)?$`; `plan` string;
`limits.requestsPerSecond` integer ≥ 1; `updatedAt` date-time. Migration value: `{tenantId, service, context, status:
succeeded|failed, error: string|null, at: date-time}`; `failed` requires `error` matching `^[A-Za-z0-9_$.]{1,200}$`
(a class name). Command value (plan 2 R4): `{commandId: uuid, tenantId: slug, kind: export|remove-audit, at:
date-time}`. Result value: `{commandId, tenantId, kind, service, context, status: succeeded|failed, location:
string|null, sha256: ^[0-9a-f]{64}$|null, bytes: integer ≥ 0|null, error: class name|null, at}`; a `succeeded`
`export` requires `location`, `sha256` and `bytes`; `failed` requires `error`.

- [ ] **Step 1: Pin the validator version.** Read Maven Central's metadata for
  `com.networknt:json-schema-validator`. Take the newest release at least two weeks old whose POM
  depends on `tools.jackson.core:jackson-databind` (Jackson 3). If no release does, take the newest
  1.x, test classpath only. Record the version for P51's `Versions:` line (Task 24).
- [ ] **Step 2: Write the failing test** `TenantEventSchemasTest`, which loads both schemas with the
  validator (draft 2020-12):
  - `activeExampleIsValid`; `removedExampleIsValid`; `migrationExamplesAreValid`; `uppercaseSlugIsRefused`
    (`"id":"Alpha"`); `unknownModeIsRefused` (`"modes":["sso"]`); `unknownTopLevelFieldIsRefused`;
    `failedMigrationWithoutErrorIsRefused`; `errorWithSpacesIsRefused` (`"error":"could not connect"`);
    `commandExamplesAreValid`; `unknownCommandKindIsRefused`; `succeededExportWithoutSha256IsRefused`.
- [ ] **Step 3:** Run `bash scripts/build-sample.sh --kit-only --tenancy`. Expected:
  `usage: …` exit 2 (no modifier yet).
- [ ] **Step 4:** Implement the harness modifier, the layer files, the schemas, the examples, the
  catalog entry and the check-skill lists, and move the images to 17.
- [ ] **Step 5:** Run `--kit-only --tenancy` and the full build `--tenancy` on both stacks. Expected:
  `ok   sample kit-only+messaging+tenancy` and `ok   sample full+messaging+tenancy`, with the eleven
  schema tests passing.

  Run the plain full build on both stacks and confirm there is no tenancy file:
  `find build/sample -path '*tenancy*' | wc -l` → `0`.

  Run `cd demo && ./gradlew :services:appointment:integrationTest` and the same in `demo-servlet`.
  Expected: `BUILD SUCCESSFUL` on Postgres 17.

  Run `bash scripts/check-skill.sh all`. Expected: ok.
- [ ] **Step 6:** Commit `feat(kit): tenancy layer skeleton, tenant event schemas, harness --tenancy; Postgres 17`.

### Task 2: `Caller` carries the tenant; `TenantContext`; log, span and baggage (base kit)

**Files:**
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/security/Caller.java`.
- Create in `S/kit/common/src/main/java/{{rootPath}}/core/security/`:
  - `TenantJwtAuthenticationToken.java`;
  - `TenantClaimsConverter.java`.
- Create `S/kit/{reactive,servlet}/src/main/java/{{rootPath}}/core/security/TenantContext.java`.
- Modify on both stacks:
  - `SecurityConfig.java`: when `${elioo.tenancy.enabled:false}`, wrap the JWT converter in
    `TenantClaimsConverter`;
  - `CallerArgumentResolver.java`: `toCaller` reads the tenant;
  - `CallerContextFilter.java`: puts `tenantId` in the MDC, tags the span `tenant.id`, and writes
    the baggage `tenantId`;
  - `core/config/BaggageConfig.java`: the caller's own `tenantId` baggage is never extracted, as
    with `userId`.
- Modify the servlet's `CallerBaggageFilter.java` (opens `tenantId` baggage beside `userId`).
- Modify the reactive `core/logging/ContextPropagationConfig.java`:
  - add `MDCKeys.TENANT_ID` to the propagated keys;
  - register a `ThreadLocalAccessor` for `TenantContext.KEY`.
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/filters/MDCKeys.java` (add
  `TENANT_ID = "tenantId"`).
- Modify `S/kit/common/src/main/resources/logback-spring.xml`. `tenantId` is written only when
  present, as `userId` is.
- Modify `S/kit/common/tenancy/src/main/resources/tenancy.properties`:
  `management.tracing.baggage.remote-fields=userId,tenantId` and
  `management.tracing.baggage.correlation.fields=userId,tenantId`.
- Tests:
  - `S/kit/common/src/test/java/{{rootPath}}/core/security/CallerTest.java` and
    `TenantClaimsConverterTest.java`;
  - both stacks: `src/integrationTest/java/{{rootPath}}/integration/security/CallerTenantIntegrationTest.java`;
  - the reactive `src/test/.../core/security/TenantContextTest.java`, and the servlet one.

**Interfaces (Produces):**

```java
public record Caller(String userId, Set<String> roles, String tenantId) {
    public static final Pattern TENANT_SLUG = Pattern.compile("[a-z][a-z0-9-]{1,30}");
    public Caller(String userId, Set<String> roles) { this(userId, roles, null); }  // kept: every caller that predates tenancy
    // tenantId: null, or matches TENANT_SLUG, else IllegalArgumentException("A tenant id is a slug")
    public boolean hasTenant();
}
public final class TenantJwtAuthenticationToken extends JwtAuthenticationToken {
    public static final String TENANT_CLAIM = "tenant_id", MODE_CLAIM = "tenant_mode", API_CLIENT = "api-client";
    public TenantJwtAuthenticationToken(JwtAuthenticationToken verified); // copies jwt, authorities, name; reads both claims
    public String tenantId();    // null when absent or not a slug (never an exception: the request then has no tenant)
    public String tenantMode();  // the raw claim, or null
}
public final class TenantClaimsConverter implements Converter<Jwt, AbstractAuthenticationToken> {
    public TenantClaimsConverter(Converter<Jwt, ? extends AbstractAuthenticationToken> delegate);
}
// servlet
public final class TenantContext {
    public static Optional<String> current();
    public static Scope open(String tenantId);           // restores the outer value on close; null clears
    public interface Scope extends AutoCloseable { @Override void close(); }
}
// reactive
public final class TenantContext {
    public static final String KEY = "elioo.tenantId";
    public static Mono<Optional<String>> current();      // the Reactor context, else the thread-local
    public static Context with(String tenantId);         // for contextWrite
    public static Scope open(String tenantId);           // the thread-local (listener threads); block() captures it
    public interface Scope extends AutoCloseable { @Override void close(); }
}
```

Also produced: `MDCKeys.TENANT_ID = "tenantId"`, which plan 3's gateway takes through its drift-checked
kit copy.

`CallerArgumentResolver.toCaller(Authentication)` keeps its signature on both stacks. It sets
`tenantId` from `TenantJwtAuthenticationToken.tenantId()` and leaves it `null` for any other token.
`CallerContextFilter` does not bind `TenantContext`: Task 6's admission does, on tenant routes only.

- [ ] **Step 1: Write the failing tests:**
  - `CallerTest`:
    - `tenantIsOptional`; `tenantMustBeASlug` (`"Alpha"`, `"a"`, a 32-character slug →
      `IllegalArgumentException`); `twoArgumentCallerHasNoTenant`.
  - `TenantClaimsConverterTest`:
    - `readsTenantAndMode`; `malformedTenantClaimIsNoTenant` (`"tenant_id":"../x"` → `tenantId()` null);
      `keepsDelegatesAuthorities`.
  - `TenantContextTest`:
    - `openAndCloseRestoreOuter` (servlet: nested `open` calls);
    - `reactorContextWinsOverThreadLocal` (reactive);
    - `blockCapturesThreadLocal`: inside `open("alpha")`, `TenantContext.current().block()` is
      `Optional.of("alpha")`.
  - `CallerTenantIntegrationTest` (both stacks; `WhoAmIRoute` gains `tenantId` in its answer):
    - `tenantClaimReachesCallerWhenTenancyOn`
      (`@TestPropertySource(properties = "elioo.tenancy.enabled=true")`);
    - `tenantIdIsOnEveryLogLineAfterAuthentication` (`LogLines`);
    - `spanCarriesTenantIdAttribute` (the test span exporter's finished server span has
      `tenant.id=alpha`);
    - `outboundBaggageCarriesTenantId` (WireMock downstream gets `baggage` containing
      `tenantId=alpha`);
    - `callerTenantHeaderIsIgnored`: header `X-Tenant: beta` and baggage `tenantId=beta` on an alpha
      token. The caller's tenant is `alpha`, and the log lines say `alpha`;
    - `tenantClaimIgnoredWhenTenancyOff` (Review Focus 4): no property, so `tenantId` is `null` and
      no log line has `tenantId`.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --kit-only` on both stacks. Expected: compile
  failure.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` and the full sample on both stacks, with and without `--tenancy`.
  Expected: ok. The existing `Caller` call sites (two arguments) compile unchanged.
- [ ] **Step 5:** Commit `feat(kit): Caller carries the tenant from the token; tenantId in logs, spans and baggage (P51)`.

### Task 3: `X-Subject-Ref` for `api-client` tokens (base kit)

**Files:**
- Create `S/kit/common/src/main/java/{{rootPath}}/core/security/SubjectRef.java`.
- Modify `CallerContextFilter.java` on both stacks:
  - the caller is built once per request, with the subject ref applied, and stored in the attribute
    `CALLER_ATTRIBUTE` (the servlet stack adds the attribute);
  - `CallerArgumentResolver` and `currentOrNull()`/`from(ServerRequest)` read that attribute first,
    and fall back to `toCaller(authentication)` outside a request.
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/filters/HeaderNames.java`: add
  `SUBJECT_REF = "x-subject-ref"`.
- Tests:
  - `S/kit/common/src/test/.../core/security/SubjectRefTest.java`;
  - both stacks: `integration/security/SubjectRefIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class SubjectRef {
    public static final String PREFIX = "ref:";
    public static final String WARNING = "X-Subject-Ref ignored: the token is not an api-client tenant's client token";
    public static Optional<String> userIdOf(String headerValue);  // "ref:" + value when it matches [A-Za-z0-9._-]{1,128}
    public static boolean valid(String headerValue);
}
```

**Rules** (T§5.3, R16):
- An `api-client` token (`TenantJwtAuthenticationToken.tenantMode()` equal to `api-client`):
  - with a valid header, `Caller.userId` is `ref:<value>` and the roles are the token's;
  - with an invalid header, the request answers 400 `FIELD_INVALID`;
  - with no header, the caller is the client itself.
- Any other token with the header: the header is ignored and one WARN `SubjectRef.WARNING` is
  logged, without the value.
- With tenancy off, the header is ignored silently.

- [ ] **Step 1: Write the failing tests:**
  - `SubjectRefTest`:
    - `acceptsTheAlphabet` (`doc-17.a_B`); `refuses129Characters`; `refusesSpaceAndColon`; `prefixesRef`.
  - `SubjectRefIntegrationTest` (tenancy on):
    - `apiClientTokenActsAsTheOpaqueDoctor` (`WhoAmI` answers `ref:doc-17`, the client's roles, and
      tenant `alpha`);
    - `subjectRefIsTheLogUserId`;
    - `userTokenIgnoresSubjectRefWithOneWarn` (`userId` is the token's subject; exactly one WARN
      line equal to `SubjectRef.WARNING`; the value `doc-17` is on no line);
    - `malformedSubjectRefIs400`;
    - `apiClientWithoutHeaderIsTheClient`.
- [ ] **Step 2:** Run `--kit-only` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` and the full sample on both stacks, with and without `--tenancy`.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): X-Subject-Ref trusted only with an api-client token (P51)`.

### Task 4: Tenant routes and platform routes in `RouteRoleCheck`

**Files:**
- Create `S/kit/common/src/main/java/{{rootPath}}/core/security/RouteTenancy.java`.
- Modify `RouteRoleCheck.java` on both stacks:
  - the constructor gains `ObjectProvider<RouteTenancy>`;
  - when a bean is present, `verify` also refuses its `offending` patterns, in the same
    `IllegalStateException`;
  - `patternsOf` becomes `public static`.
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenancyProperties.java`, which later tasks extend;
  - `TenantRoutes.java` (implements `RouteTenancy`);
  - `TenancyConfig.java`: `@Configuration @ConditionalOnProperty("elioo.tenancy.enabled") @EnableConfigurationProperties(TenancyProperties.class)`.
- Modify `tenancy.properties`: `elioo.tenancy.context=${TENANCY_CONTEXT:{{schema}}}`,
  `elioo.tenancy.tenant-routes=/api/**` and `elioo.tenancy.platform-routes=`.
- Tests:
  - `S/kit/common/tenancy/src/test/.../core/tenancy/TenantRoutesTest.java`;
  - both stacks: `S/kit/<stack>/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/RouteTenancyCheckIntegrationTest.java`.
- Violation fixtures, each with `TENANCY`, `TASKS` (`integrationTest`), `files/` and `EXPECT`. Each
  `EXPECT` names `Routes that are neither tenant nor platform routes`, then the class:
  - `tests/sample/violations/common/route_is_neither_tenant_nor_platform/`: an
    `application.properties` fragment setting `elioo.tenancy.tenant-routes=/api/v1/meds/doctor/**`,
    with the slice under `patient`;
  - `tests/sample/violations/common/public_route_is_a_tenant_route/`: a
    `vitalsign/adapter/in/controller/VitalSignPublicController.java` under `/api/v1/meds/public/…`,
    with no platform route.

**Interfaces (Produces):**

```java
public interface RouteTenancy {
    /** Each /api pattern that breaks R4, with its reason: "<pattern> (neither|both|public tenant route)"; and
     *  each platform pattern matching no route: "<pattern> (matches no route)". Empty when all is well. */
    List<String> offending(Collection<String> patterns);
}
@ConfigurationProperties("elioo.tenancy") @Validated
public record TenancyProperties(boolean enabled,
        @NotNull @Pattern(regexp = "^[a-z][a-z0-9_]{0,24}$") String context,
        @DefaultValue("/api/**") List<String> tenantRoutes,
        @DefaultValue List<String> platformRoutes) {
    public boolean isTenantRoute(String path);   // PathPatternParser match; a platform match wins only if not also tenant (refused at start)
}
```

- [ ] **Step 1: Write the failing tests:**
  - `TenantRoutesTest`:
    - `defaultMakesEveryApiRouteATenantRoute`; `routeInBothIsRefused`; `routeInNeitherIsRefused`;
      `publicRouteMustBePlatform`; `platformPatternMatchingNothingIsRefused`.
    - `contextLongerThan25IsRefused` (Review Focus 3: binding `elioo.tenancy.context` of 26
      characters fails validation);
    - `contextWithDashIsRefused`.
  - `RouteTenancyCheckIntegrationTest`:
    - `startsWithTenantAndPlatformRoutesDeclared`;
    - `refusesStartWhenARouteIsNeither`. The context fails, and the cause's message names the
      pattern and `(neither)`.
- [ ] **Step 2:** Write both fixtures. Run `--violation route_is_neither_tenant_nor_platform` and
  `--violation public_route_is_a_tenant_route` on both stacks. Expected:
  `FAIL … the rule did not fire`.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run both fixtures on both stacks. Expected: `ok   sample --violation …+messaging+tenancy`.
  Run the full sample on both stacks, plain and with `--tenancy`. Expected: ok, because the sample's
  routes all match `/api/**`.
- [ ] **Step 5:** Commit `feat(kit): RouteRoleCheck refuses a route that is neither a tenant nor a platform route (P51)`.

### Task 5: The tenant directory, its sources and readiness

**Files:**
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenantRecord.java`, `TenantStatus.java`, `TenantMode.java` and `InvalidTenantRecordException.java`;
  - `TenantDirectory.java`, `TenantSource.java`, `KafkaTenantSource.java` and `FileTenantSource.java`;
  - `TenantDirectoryHealth.java`;
  - `TenantNames.java`.
- Modify `TenancyProperties`: add `Directory directory`.
- Modify `TenancyConfig`. Its `@Bean("tenantRegistry") TenantDirectoryHealth` makes the indicator's
  name `tenantRegistry`.
- Modify `tenancy.properties`:
  - `elioo.tenancy.directory.source=${TENANCY_DIRECTORY_SOURCE:kafka}`;
  - `elioo.tenancy.directory.topic=platform.tenant.v1`;
  - `management.endpoint.health.probes.enabled=true`;
  - `management.endpoint.health.group.readiness.include=readinessState,tenantRegistry`.
- Modify `S/kit/<stack>/src/test/java/{{rootPath}}/ArchitectureTest.java` on both stacks:
  - `kafka_producers_only_in_core_messaging` and `kafka_types_only_in_core_and_inbound_messaging`
    also allow `{{root}}.core.tenancy..`;
  - the `because` text adds "and the tenancy layer's directory and migration reports (P51)".
- Create `S/kit/common/src/integrationTest/java/{{rootPath}}/integration/TestTenancy.java`, the
  inert version: `static void properties(DynamicPropertyRegistry r) {}`.
  `AbstractIntegrationTest.configureProperties` calls it on both stacks.
- Create `S/kit/common/tenancy/src/integrationTest/java/{{rootPath}}/integration/TestTenancy.java`,
  the real one: it registers `elioo.tenancy.directory.source=file` and
  `elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json`. Add its path to `REPLACES`.
- Create `S/kit/common/tenancy/src/integrationTest/resources/tenancy/test-tenants.json`, a JSON array
  in the `platform.tenant.v1` value shape:

  | Tenant | Modes | Status | Placement (context `{{schema}}`) |
  |---|---|---|---|
  | `alpha` | `realm`, `organization`, `api-client`; realm `t-alpha` | `active` | `shared-1`/`t_alpha` |
  | `beta` | `realm`, `organization`; realm `t-beta` | `active` | `shared-1`/`t_beta` |
  | `north-clinic` | `organization` | `active` | `shared-1`/`t_north_clinic` |
  | `delta` | `organization` | `active` | `own-1`/`t_delta` |
  | `gamma` | (any) | `suspended` | (any) |
  | `omega` | (any) | `provisioning` | (any) |
- Tests:
  - `S/kit/common/tenancy/src/test/.../core/tenancy/TenantRecordTest.java`,
    `TenantDirectoryTest.java`, `TenantNamesTest.java` and `FileTenantSourceTest.java`;
  - both stacks: `S/kit/<stack>/tenancy/src/integrationTest/.../tenancy/KafkaTenantSourceIntegrationTest.java`,
    which extends `AbstractMessagingIntegrationTest`.

**Interfaces (Produces):**

```java
public record TenantRecord(String id, String name, Set<TenantMode> modes, Identity identity, List<String> hosts,
        Map<String, Placement> placements, TenantStatus status, String plan, Offboarding offboarding,
        Limits limits, Instant updatedAt) {
    public record Identity(String realm, String organizationId, List<String> clientIds) {}
    public record Placement(String database, String schema) {}
    public record Offboarding(boolean exportRequired, int graceDays, int dataRetentionDays, String auditRetention) {}
    public record Limits(int requestsPerSecond) {}
    public static TenantRecord read(JsonMapper mapper, String json);   // unknown fields ignored; InvalidTenantRecordException names the field, never a value
    public Optional<Placement> placementFor(String context);
}
public enum TenantStatus { PROVISIONING, ACTIVE, SUSPENDED, OFFBOARDING, REMOVED }        // JSON lower case
public enum TenantMode { REALM, ORGANIZATION, API_CLIENT; public static TenantMode of(String claim); } // "realm","organization","api-client"
public final class TenantDirectory {
    public Optional<TenantRecord> find(String tenantId);
    public Collection<TenantRecord> all();
    public void apply(String key, String value);   // null value: ignored, one WARN; an older updatedAt than held: ignored
    public void markCaughtUp();
    public boolean caughtUp();
    public void onChange(Consumer<TenantRecord> listener);
}
public interface TenantSource extends SmartLifecycle {}   // fills the directory; marks it caught up
// KafkaTenantSource: platform thread "elioo-tenant-directory"; KafkaConsumer with no group.id,
//   enable.auto.commit=false, assign(all partitions), seekToBeginning; caught up once every position
//   >= the end offsets read at start; polls forever after; on a poll error logs WARN by class and retries after 1 s.
// FileTenantSource(Resource file): reads the array once, then caught up.
public final class TenantDirectoryHealth implements HealthIndicator {}  // OUT_OF_SERVICE until caughtUp(), then UP; details: tenants=<count>
public final class TenantNames {
    public static String schema(String slug);                                   // "t_" + slug with '-' → '_'
    public static String role(String slug, String context, boolean readOnly);   // "t_<slug_>__<context>_rw|_ro"
}
```

- [ ] **Step 1: Write the failing tests:**
  - `TenantRecordTest`:
    - `readsTheActiveExample` (Task 1's example file, read from the test resources); `ignoresUnknownField`;
      `badStatusIsInvalidRecord`, whose message names `status` and not the value.
  - `TenantDirectoryTest`:
    - `newerUpdatedAtWins`; `olderUpdatedAtIgnored`; `nullValueIgnoredWithOneWarn`;
      `notCaughtUpUntilMarked`; `listenersSeeEveryApply`.
  - `TenantNamesTest`:
    - `schemaTurnsDashIntoUnderscore` (`north-clinic` → `t_north_clinic`); `roleNames` (`alpha`, `meds`,
      false → `t_alpha__meds_rw`); `longestNamesFit63Bytes` (a 31-character slug and a 25-character context
      give a 63-byte role).
  - `FileTenantSourceTest`: `readsAllAndCatchesUp`.
  - `KafkaTenantSourceIntegrationTest`:
    - `readsToTheEndBeforeReady`: three records are produced first, and the health is UP with
      `tenants=3`;
    - `notReadyWhileBehind`: the source is started before the topic exists, so the health stays
      `OUT_OF_SERVICE`;
    - `laterRecordArrivesWithinSeconds`;
    - `everyInstanceReadsAllPartitions`: two sources each hold all six partitions' records.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy`, the full sample with `--tenancy` (its tests now read
  the file source), and the plain builds, on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): tenant directory from platform.tenant.v1; readiness waits for it (P51)`.

### Task 6: Request admission, `Retry-After`, tenant tokens in tests, the metric tag

**Files:**
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java`. Add an "Access"
  block entry `TENANT_SUSPENDED(403, "Tenant is suspended")` and
  `TENANT_MODE_MISMATCH(403, "This tenant does not use this access mode")`. Add an "Infrastructure"
  entry `TENANT_NOT_READY(503, "Tenant is not ready yet; retry shortly")`. Update
  `tests/sample/error-codes.txt` if check-skill lists the kit codes there.
- Modify `SecurityErrorWriter.java` and `GlobalExceptionHandler.java` on both stacks:
  `TENANT_NOT_READY` adds `Retry-After: 5`.
- Create `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantAdmission.java` and
  `TenantObservationFilter.java`.
- Create `S/kit/{reactive,servlet}/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionFilter.java`.
  It goes in the security chain right after `CallerContextFilter`:
  - reactive: a `WebFilter` added by a `SecurityWebFilterChain` customizer bean;
  - servlet: added through Spring Security's `HttpSecurity` customizer bean.

  Base `SecurityConfig` applies any `ObjectProvider<…Customizer>` beans, which this task adds.
- Modify `TenancyProperties`: add `@DefaultValue("http.server.requests") List<String> tenantTaggedMetrics`.
- Modify both `TestTenancy.java` and `S/kit/common/src/integrationTest/.../security/TestJwts.java`.
  `TestTenancy.defaultTenant()` is inert `Optional.empty()` in the base kit and `Optional.of("alpha")`
  in the layer. When it is present, `TestJwts.token(subject, roles…)` adds `tenant_id=alpha` and
  `tenant_mode=organization`. Add:

  ```java
  public static String tenantToken(String subject, String tenantId, String mode, String... roles);   // mode "realm": issuer ISSUER + "/realms/t-" + tenantId (plan 2 R9)
  public static String serviceToken(String subject);   // holds the service role, no tenant
  ```
- Tests:
  - `S/kit/common/tenancy/src/test/.../TenantAdmissionTest.java`;
  - both stacks: `S/kit/<stack>/tenancy/src/integrationTest/.../tenancy/TenantAdmissionIntegrationTest.java`
    and `TenantMetricsIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class TenantAdmission {
    public TenantAdmission(TenantDirectory directory, TenancyProperties properties);
    /** Empty = admitted. Order: no tenant → AUTH_REQUIRED; not in directory → TENANT_NOT_READY (R3);
     *  REMOVED → AUTH_REQUIRED; SUSPENDED or OFFBOARDING → TENANT_SUSPENDED; PROVISIONING → TENANT_NOT_READY;
     *  mode not in modes → TENANT_MODE_MISMATCH; mode REALM and issuer realm ≠ identity.realm → AUTH_REQUIRED;
     *  no placement for the context → TENANT_NOT_READY. A service token (R5) → AUTH_REQUIRED. */
    public Optional<ErrorCode> check(Caller caller, String tenantMode, String issuer, boolean serviceToken);
    public static Optional<String> realmOf(String issuer);   // the segment after "/realms/", else empty
}
public final class TenantObservationFilter implements ObservationFilter {}  // adds low-cardinality tenant=<slug>|none to listed observations only
```

Also produced: the three tenant codes in the kit's `ErrorCode`. Plan 3's gateway gets them through its
drift-checked `ErrorCode` copy; the gateway's `error-codes.txt` is not touched.

`TenantAdmissionFilter` works as follows:
- On a tenant route (`TenancyProperties.isTenantRoute`):
  - when `check` is empty, it binds `TenantContext` for the rest of the chain
    (`contextWrite(TenantContext.with(id))` or `TenantContext.open(id)` in `try`);
  - otherwise it answers the error through `SecurityErrorWriter`.
- On a platform route it binds nothing.

- [ ] **Step 1: Write the failing tests:**
  - `TenantAdmissionTest`, one test per outcome, in the order of the Javadoc:
    - `noTenantIs401`; `unknownTenantIsNotReady`; `removedIs401`; `suspendedIs403Suspended`;
      `offboardingIs403Suspended`; `provisioningIsNotReady`; `modeMismatchIs403`;
      `realmIssuerMismatchIs401`; `missingPlacementIsNotReady`; `serviceTokenOnTenantRouteIs401`;
      `activeTenantIsAdmitted`.
  - `TenantAdmissionIntegrationTest`, the same outcomes over HTTP:
    - status, `code` in the problem body;
    - `notReadyCarriesRetryAfter5` (`Retry-After: 5`); `platformRouteNeedsNoTenant`;
      `platformRouteBindsNoTenantEvenWithOne` (the route answers `TenantContext.current()` empty).
  - `TenantMetricsIntegrationTest`:
    - `httpServerRequestsCarryTenantTag` (`tenant=alpha`); `otherMetersCarryNoTenantTag`
      (`http.client.requests` has no `tenant` key); `anonymousIsTaggedNone`.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy`, the full sample with `--tenancy` (the slice's tests
  now send alpha tokens), and the plain builds, on both stacks. Expected: ok. Plain renders hold no
  `TENANT_` reference outside `ErrorCode`.
- [ ] **Step 5:** Commit `feat(kit): tenant admission — status, mode, readiness; Retry-After; tenant metric tag (P51)`.

### Task 7: Realm issuers from the directory (realm mode)

**Files:**
- Create `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantIssuers.java`.
- Create `S/kit/{reactive,servlet}/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantIssuerResolver.java`:
  - servlet: `AuthenticationManagerResolver<HttpServletRequest>` over Spring's
    `JwtIssuerAuthenticationManagerResolver`;
  - reactive: `ReactiveAuthenticationManagerResolver<ServerWebExchange>` over
    `JwtIssuerReactiveAuthenticationManagerResolver`.

  Each issuer's manager uses the kit's converter (Task 2) and audience validator.
- Modify base `SecurityConfig.verifyJwt` on both stacks. With an `ObjectProvider` of the resolver
  type present, call `oauth2ResourceServer(o -> o.authenticationManagerResolver(resolver))` instead
  of the single decoder.
- Modify `TenancyProperties`: add `String issuerBase` (e.g. `https://id.example.org/realms/`;
  required when any tenant uses `realm`).
- Modify base `S/kit/<stack>/src/integrationTest/.../security/TestSecurityConfig.java`. Add a
  `@Bean @Primary JwtDecoderFactory<String> testIssuerDecoders()` (reactive:
  `ReactiveJwtDecoderFactory<String>`). It returns test-key decoders that also check that `iss`
  equals the issuer asked for. It is unused without tenancy.
- Modify `tenancy.properties`: `elioo.tenancy.issuer-base=${TENANCY_ISSUER_BASE:}`.
- Test: both stacks, `integration/tenancy/RealmIssuerIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class TenantIssuers {
    public TenantIssuers(TenantDirectory directory, TenancyProperties properties, String sharedIssuer);
    /** True for the shared realm's issuer (spring.security.oauth2.resourceserver.jwt.issuer-uri) and for
     *  issuerBase + realm of every directory tenant with mode REALM and status other than REMOVED. */
    public boolean trusted(String issuer);
    /** An issuer under issuerBase whose realm no directory record names yet (R3): answered 503 TENANT_NOT_READY. */
    public boolean pending(String issuer);
}
```

The realm is the record's `identity.realm` (`t-<slug>`, plan 2 R9); the kit never derives it from the slug.
`issuer-base` ends in `/realms/` and means the same as plan 3's shared Keycloak public base: a tenant
realm's issuer is `issuer-base + identity.realm`. A `pending` issuer gets a manager that fails with an
`AuthenticationServiceException` the entry point answers as 503 `TENANT_NOT_READY`, `Retry-After: 5`, with no
decoder built; any other untrusted issuer is 401.

Decoders are built by the `JwtDecoderFactory<String>` (or reactive) bean. The default is
`NimbusJwtDecoder.withIssuerLocation(issuer)` plus the audience validator, cached per issuer.

- [ ] **Step 1: Write the failing tests** (`RealmIssuerIntegrationTest`, `issuerBase=http://test-issuer/realms/`):
  - `knownRealmTokenIsAccepted` (a `t-alpha` realm token answers 200); `unknownRealmIsNotReady` (realm
    `t-zeta` is not in the directory: 503 `TENANT_NOT_READY`, R3); `removedRealmIs401`;
    `issuerOutsideBaseIs401`; `realmTokenClaimingOtherTenantIs401` (issuer realm `t-alpha`, `tenant_id=beta`);
    `sharedRealmTokenStillAccepted` (organization mode, issuer `http://test-issuer`).
  - `realmAddedLaterIsAcceptedAfterItArrives` (`directory.apply` adds realm `t-epsilon`, and the next
    request is 200).
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy`, the full sample with and without `--tenancy`, on both
  stacks. Expected: ok, and every existing JWT test is unchanged.
- [ ] **Step 5:** Commit `feat(kit): realm-mode issuers come from the tenant directory (P51)`.

### Task 8: The `migrate` run mode without tenancy (base kit)

**Files:**
- Create in `S/kit/common/src/main/java/{{rootPath}}/core/migrate/`:
  - `MigrateMode.java`, `MigrateProperties.java` and `MigrateModeEnvironment.java`;
  - `ChangelogRunner.java`, `MigrationPlan.java`, `SingleSchemaMigrationPlan.java` and
    `MigrateRunner.java`;
  - `MigrationStep.java` and `MigrationSteps.java` (R19);
  - `MigrateConfig.java` and `NotMigrating.java`.
- Create `S/kit/common/src/main/resources/META-INF/spring.factories`, registering
  `MigrateModeEnvironment` under Boot 4's `EnvironmentPostProcessor` key. Verify the interface's
  package in Boot 4.1.3, `org.springframework.boot.EnvironmentPostProcessor`.
- Modify both stacks' `application.properties`:
  - `spring.liquibase.enabled=${LIQUIBASE_AT_STARTUP:true}`;
  - `elioo.migrate.username=${MIGRATOR_DB_USERNAME:${DB_USERNAME}}`;
  - `elioo.migrate.password=${MIGRATOR_DB_PASSWORD:${DB_PASSWORD}}`;
  - `elioo.migrate.parallelism=${MIGRATE_PARALLELISM:4}`;
  - `elioo.migrate.lock-wait=${MIGRATE_LOCK_WAIT:5m}`;
  - `elioo.migrate.directory-timeout=${MIGRATE_DIRECTORY_TIMEOUT:60s}`.
- Annotate with `@NotMigrating` the kit's scheduled jobs and lifecycles: the idempotency purge, the
  flag refresher and registrar, the outbox relay, the audit job and `RepublishRunner`.
- Add `kit/common/src/main/java/{{rootPath}}/core/migrate/*` and the `spring.factories` file to
  `KIT_COMMON_FILES` in check-skill.
- Tests:
  - `S/kit/common/src/test/.../core/migrate/MigrateModeTest.java`, `MigrateModeEnvironmentTest.java`
    and `MigrateRunnerTest.java`;
  - both stacks: `src/integrationTest/.../integration/migrate/MigrateDeployIntegrationTest.java`.

**Interfaces (Produces):**

```java
public enum MigrateMode { DEPLOY, WATCH; public static Optional<MigrateMode> of(String value); }   // "deploy"/"watch"; blank → empty; else IllegalArgumentException
@ConfigurationProperties("elioo.migrate")
public record MigrateProperties(String mode /* the run's --elioo.migrate */, String username, String password,
        @Min(1) @Max(64) int parallelism, @NotNull Duration lockWait, @NotNull Duration directoryTimeout) {}
/** When elioo.migrate is set (Task 17 adds elioo.export), adds a highest-precedence source "elioo-migrate-mode":
 *  spring.main.web-application-type=none, spring.liquibase.enabled=false, elioo.messaging.enabled=false,
 *  spring.kafka.listener.auto-startup=false, elioo.flags.enabled=false, elioo.audit.enabled=false. */
public final class MigrateModeEnvironment implements EnvironmentPostProcessor {}
public final class ChangelogRunner {
    /** Applies changelog over con; returns the number of changesets run. defaultSchema/liquibaseSchema may be null (Liquibase's defaults). */
    public static int update(Connection con, String changelog, String defaultSchema, String liquibaseSchema, Duration lockWait);
}
public interface MigrationPlan {
    int deploy();                       // exit code: 0 or 1
    boolean watches();
    void watch() throws InterruptedException;   // only when watches()
}
public final class SingleSchemaMigrationPlan implements MigrationPlan {}   // db/changelog/db.changelog-master.yaml over the JDBC URL (servlet spring.datasource.url, reactive spring.liquibase.url) as elioo.migrate.username;
                                                                           // then MigrationSteps.afterDatabase(con, MigrationStep.MAIN) on the same connection
/** R19. Plan 4's CdcMigrationStep implements it. */
public interface MigrationStep {
    String MAIN = "main";                                                   // the alias without tenancy
    void afterDatabase(Connection migrator, String databaseAlias) throws SQLException;
    default void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException {}
}
public final class MigrationSteps {   // every MigrationStep bean, in @Order order; none = no-op
    public void afterDatabase(Connection migrator, String alias) throws SQLException;
    public void afterTenantSchema(Connection migrator, String tenantId, String schema) throws SQLException;
}
public final class MigrateRunner implements ApplicationRunner {
    public MigrateRunner(MigrateProperties properties, MigrationPlan plan, ConfigurableApplicationContext context, IntConsumer exit);
    // DEPLOY → exit(plan.deploy()); WATCH and !plan.watches() → ERROR "elioo.migrate=watch needs tenancy", exit 2;
    // WATCH → deploy, then watch until the context closes (exit 1 if deploy failed)
}
@Target({TYPE, METHOD}) @Retention(RUNTIME) @ConditionalOnExpression("'${elioo.migrate:}' == ''")
public @interface NotMigrating {}
```

- [ ] **Step 1: Write the failing tests:**
  - `MigrateModeTest`: `parsesDeployAndWatch`, `blankIsNone` and `unknownRefused`.
  - `MigrateModeEnvironmentTest`: `setsTheSixPropertiesOnlyWhenMigrating`, and
    `overridesTheServicesOwnValues` (`elioo.messaging.enabled=true` stays `false`).
  - `MigrateRunnerTest`:
    - `deployExitsWithThePlansCode`; `watchWithoutTenancyExits2`; `noModeDoesNothing`.
  - `MigrateDeployIntegrationTest`:
    - `deployAppliesTheMasterAndExits0` (a fresh database; `SpringApplication` run with
      `--elioo.migrate=deploy`; the exit recorder says 0; the slice table exists);
    - `secondDeployRunsNoChangeset` (the log line has `changesets=0`);
    - `noWebServerNoListenersNoRelayInMigrateMode` (no `WebServer` bean; no
      `OutboxRelay`/`IdempotencyKeyExpiry` bean);
    - `failingChangesetExits1`;
    - `appWithLiquibaseAtStartupFalseAppliesNothing`;
    - `migrateCallsStepsAfterChangelogs` (two test `MigrationStep` beans with `@Order` 2 and 1: called in
      order, with alias `main`, after the slice table exists, on a connection whose `current_user` is the
      migrator);
    - `failingStepExits1`.
- [ ] **Step 2:** Run `--kit-only` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` and the full sample on both stacks, plain, `--messaging`,
  `--audit` and `--tenancy`. Expected: ok, with start-up Liquibase unchanged in every one.
- [ ] **Step 5:** Commit `feat(kit): the migrate run mode — deploy applies the changelogs and exits (P51)`.

### Task 9: Database roles and schemas: bootstrap and provisioning SQL

**Files:**
- Create `S/kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql`. A DBA runs it once per
  database as a superuser; the compose files and Task 13's tests run it too. It is idempotent
  (`DO $$ … IF NOT EXISTS … $$`). Rendered names: `app_{{service}}` and `migrator_{{service}}`.
  - Roles (cluster-wide, if missing): `app_{{service}} LOGIN`, `migrator_{{service}} LOGIN`, `tenant_owner`
    (granted to `migrator_{{service}}`), `ref_writer`, `ref_reader`, `tenant_platform` (all `NOLOGIN`). Passwords are
    set out of band.
  - Schemas owned by `migrator_{{service}}`: `no_tenant` (empty, no grant to anyone), `ref`, `platform`.
  - `ref`: `GRANT USAGE ON SCHEMA ref TO ref_reader, ref_writer`; `ALTER DEFAULT PRIVILEGES FOR ROLE
    migrator_{{service}} IN SCHEMA ref` grants `SELECT ON TABLES` to `ref_reader` and `SELECT, INSERT, UPDATE,
    DELETE` to `ref_writer`; `GRANT ref_reader TO app_{{service}}` (inheriting: platform routes read `ref`).
  - `GRANT USAGE ON SCHEMA platform TO tenant_platform, app_{{service}}`.
  - `ALTER ROLE app_{{service}} IN DATABASE <current> SET search_path = no_tenant` (built with
    `format('%I', current_database())`); `REVOKE CREATE ON SCHEMA public FROM PUBLIC`;
    `GRANT CONNECT ON DATABASE <current> TO app_{{service}}, migrator_{{service}}`.
- Create `S/kit/common/tenancy/src/test/resources/tenancy/provision-tenant.sql`. It is the reference
  for plan 2's registry, run as `tenant_provisioner` or a superuser, with the variables `${slug}`,
  `${schema}`, `${context}` and `${service}` substituted by the caller.
  `CREATE SCHEMA ${schema} AUTHORIZATION tenant_owner`; `CREATE ROLE t_<slug_>__${context}_rw NOLOGIN` and `_ro`;
  `GRANT USAGE ON SCHEMA ${schema}` to both; `ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA ${schema}`
  granting `SELECT, INSERT, UPDATE, DELETE ON TABLES` and `USAGE, SELECT ON SEQUENCES` to `_rw`, `SELECT ON TABLES`
  to `_ro`; `GRANT ref_reader, tenant_platform TO` both (inheriting);
  `GRANT <rw>, <ro> TO app_${service} WITH INHERIT FALSE, SET TRUE`.
- Create `S/kit/common/tenancy/src/test/java/{{rootPath}}/core/tenancy/TenancySql.java`, a test
  helper: `static void bootstrap(Connection superuser)` and
  `static void provision(Connection superuser, String slug, String context, String service)`.
- Test: `S/kit/<stack>/tenancy/src/integrationTest/.../tenancy/DatabaseRolesIntegrationTest.java` on
  both stacks. It uses plain JDBC on the shared Postgres 17 container, with a new database per test
  class.

- [ ] **Step 1: Write the failing tests** (`DatabaseRolesIntegrationTest`). Bootstrap, provision
  `alpha` and `beta`, and create one table in each schema as `tenant_owner`.
  - `appLoginDefaultsToNoTenant`: as `app_meds`, `SHOW search_path` is `no_tenant`, and
    `SELECT * FROM vital_sign` fails with SQLState `42P01`.
  - `grantsAreSetOnlyNotInherited`: `pg_auth_members` holds both tenant roles for `app_meds`, with
    `inherit_option = false` and `set_option = true`. This proves the grant form.
  - `appLoginCannotReadATenantTableWithoutSetRole`: `SELECT * FROM t_alpha.vital_sign` fails with
    `42501`.
  - `schemaQualifiedQueryToOtherTenantIsDenied`: after `SET ROLE t_alpha__meds_rw`,
    `SELECT * FROM t_beta.vital_sign` fails with `42501`.
  - `refTableReadableNotWritable`: with a `ref.code` table created by the migrator, the tenant role
    can `SELECT` and its `INSERT` fails with `42501`; `ref_writer` can insert.
  - `newTableNeedsNoGrant`: a second table created by `tenant_owner` is readable by `_ro` and
    writable by `_rw` at once.
  - `bootstrapIsIdempotent`: a second run makes no error.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Write the two SQL files and the helper.
- [ ] **Step 4:** Run `--kit-only --tenancy` and the full sample with `--tenancy` on both stacks.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): tenancy database bootstrap and tenant provisioning SQL — INHERIT FALSE, no_tenant (P51)`.

### Task 10: The tenant transaction and one pool per database (servlet)

**Files:**
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenantSql.java`;
  - `TenantDatabase.java` (the alias settings record).
- Modify `TenancyProperties`: add `String platformDatabase` and `Map<String, TenantDatabase> databases`.
- Create in `S/kit/servlet/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenantJdbcTransactionManager.java`, `TenantRoutingDataSource.java`, `TenantDatabases.java`;
  - `TenancyDataConfig.java`: `@ConditionalOnProperty("elioo.tenancy.platform-database")`. Until
    Task 13 sets it, the sample's `--tenancy` render keeps today's data path.
- Create `S/kit/servlet/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/`:
  - `AbstractTenancyIntegrationTest.java`. It bootstraps the shared container's two databases
    (`meds_test` as `shared-1`, `own_test` as `own-1`) and provisions `alpha`, `beta`,
    `north-clinic` and `delta`. It creates the probe table
    `tenant_probe(id uuid primary key, label text)` in each tenant schema as `tenant_owner`. It sets
    `elioo.tenancy.platform-database=shared-1` and the two aliases with `app_meds`.
  - `TenantTransactionIntegrationTest.java`;
  - `TenantPoolsIntegrationTest.java`.

**Interfaces (Produces):**

```java
public record TenantDatabase(@NotBlank String jdbcUrl, String r2dbcUrl, @NotBlank String username, String password,
        @NotNull @Min(1) Integer maxPoolSize) {}   // P36: every pool sized on purpose
public final class TenantSql {
    /** The contract's three statements, joined with "; ", for a slug already checked against Caller.TENANT_SLUG. */
    public static String firstStatements(String slug, String context, boolean readOnly);
}
public class TenantJdbcTransactionManager extends JdbcTransactionManager {
    public TenantJdbcTransactionManager(DataSource routing, TenancyProperties properties);
    /** super, then TenantSql.firstStatements for TenantContext.current() and definition.isReadOnly();
     *  no tenant: nothing (search_path stays no_tenant: fail closed). */
    @Override protected void prepareTransactionalConnection(Connection con, TransactionDefinition definition) throws SQLException;
}
public class TenantRoutingDataSource extends AbstractRoutingDataSource {
    public TenantRoutingDataSource(Map<String, DataSource> byAlias, TenantDirectory directory, TenancyProperties properties);
    /** A TenantDatabases.callOn alias; else the current tenant's placement database for the context
     *  (no placement: AppException(TENANT_NOT_READY)); else platform-database. */
    @Override protected Object determineCurrentLookupKey();
}
public final class TenantDatabases {
    public List<String> aliases();
    public static <T> T callOn(String alias, Supplier<T> work);   // for kit jobs on platform tables, without a tenant
}
```

The pools are `HikariDataSource`s named `elioo-db-<alias>`, with `maximumPoolSize` from the alias and
`connectionTimeout` from `spring.datasource.hikari.connection-timeout`. The routing `DataSource` is
`@Primary`, and Boot's own pool backs off.

- [ ] **Step 1: Write the failing tests** (both on the probe table):
  - `tenantASeesOnlyItsRows`: alpha inserts `a1` and beta inserts `b1`, each through a
    `@Transactional` probe service. Under alpha, `findAll` is `[a1]`.
  - `queryOutsideTenantTransactionFails`: `JdbcClient` `SELECT * FROM tenant_probe` with no
    transaction, under alpha, throws, and the cause's SQLState is `42P01`.
  - `readOnlyTransactionUsesRoRole`: in `@Transactional(readOnly = true)`, `current_user` is
    `t_alpha__meds_ro` and an insert fails with `42501`.
  - `firstStatementsAreTheContractsThree`: inside a transaction, `current_setting('search_path')`
    is `t_alpha, ref`, `current_user` is `t_alpha__meds_rw` and `current_setting('app.tenant')` is
    `alpha`.
  - `slugWithDashUsesUnderscoreSchemaAndDashedTenant` (Review Focus 1): for `north-clinic`, the
    schema is `t_north_clinic` and `app.tenant` is `north-clinic`.
  - `pooledConnectionCarriesNoTenantToNextRequest`. The pool is 2. 64 virtual threads alternate
    alpha and beta, each running a transaction that reads `current_user` and the tenant's own probe
    row, then, on the same connection outside any transaction (`DataSourceUtils` after commit),
    `SHOW search_path` and `current_user`. Expected: every in-transaction read matches its own
    tenant, and every after-commit read is `no_tenant` / `app_meds`.
  - `ownDatabaseTenantUsesItsOwnPool` (`TenantPoolsIntegrationTest`): `delta`'s transaction runs on
    `own_test` (`current_database()`), through the `elioo-db-own-1` pool.
  - `ownDatabaseDownAffectsOnlyThatTenant`: with `own_test` refusing connections, `delta` answers
    500 `DATABASE_ERROR` (P38) and `alpha` answers 200.
  - `platformWorkRunsOnThePlatformDatabase`: with no tenant, `current_database()` is `meds_test`.
- [ ] **Step 2:** Run `--kit-only --tenancy --stack servlet`. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy --stack servlet`, then the full sample with and without
  `--tenancy` on servlet. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit-servlet): tenant transaction and a pool per database (P51)`.

### Task 11: The tenant transaction and one pool per database (reactive)

**Files:**
- Create in `S/kit/reactive/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  `TenantR2dbcTransactionManager.java`, `TenantRoutingConnectionFactory.java`, `TenantDatabases.java`
  and `TenancyDataConfig.java` (the same condition as Task 10).
- Create in `S/kit/reactive/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/`:
  `AbstractTenancyIntegrationTest.java`, `TenantTransactionIntegrationTest.java` and
  `TenantPoolsIntegrationTest.java`, mirroring Task 10.

**Interfaces (Produces):**

```java
public class TenantR2dbcTransactionManager extends R2dbcTransactionManager {
    public TenantR2dbcTransactionManager(ConnectionFactory routing, TenancyProperties properties);
    /** super, then Mono.deferContextual: TenantContext from the context; one statement with TenantSql.firstStatements,
     *  readOnly from the definition (Spring applies no read-only per transaction on R2DBC: this IS the _ro switch). */
    @Override protected Mono<Void> prepareTransactionalConnection(Connection con, TransactionDefinition definition);
}
public class TenantRoutingConnectionFactory extends AbstractRoutingConnectionFactory {
    @Override protected Mono<Object> determineCurrentLookupKey();   // same order as the servlet routing, read from the Reactor context
}
public final class TenantDatabases {
    public List<String> aliases();
    public static Context on(String alias);   // contextWrite for kit jobs on platform tables
}
```

The pools are `ConnectionPool`s named `elioo-db-<alias>`, with `maxSize` from the alias,
`maxAcquireTime` from `spring.r2dbc.pool.max-acquire-time`, and validation depth `REMOTE` (P50's
plain-path default).

- [ ] **Step 1: Write the failing tests:** Task 10's nine tests, the same names, with `StepVerifier`.
  `pooledConnectionCarriesNoTenantToNextRequest` runs `Flux.range(0, 64).flatMap(…, 16)` on a pool
  of 2. Add:
  - `cancelledChainLeavesNoTenantOnTheConnection`. The pool is 1. An alpha transaction runs one
    statement, then `delayElement(5s)`, and is cancelled after the first statement with
    `.timeout(200ms)` and `onErrorResume`. The next acquisition (no tenant, no transaction) sees
    `SHOW search_path` = `no_tenant`, `current_user` = `app_meds` and
    `current_setting('app.tenant', true)` empty or null. Repeat 20 times.
  - `tenantSurvivesThreadHopInsideTransaction` (Review Focus 2): two statements with
    `publishOn(Schedulers.boundedElastic())` between them, both as `t_alpha__meds_rw`.
  - `readOnlyIsKitCodeOnR2dbc`: `TransactionalOperator` with a `readOnly` definition gives
    `current_user` = `t_alpha__meds_ro`.
- [ ] **Step 2:** Run `--kit-only --tenancy`, the reactive default. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy`, then the full sample with and without `--tenancy` on
  reactive. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit-reactive): tenant transaction with kit-made read-only, a pool per database (P51)`.

### Task 12: The changelog split, the `platform` schema with RLS, and migrate across tenant schemas

**Files:**
- Create in `S/kit/common/tenancy/src/main/resources/db/changelog/`:
  - `tenant/db.changelog-tenant.yaml`, whose comment says the slice includes go here;
  - `ref/db.changelog-ref.yaml`;
  - `platform/db.changelog-platform.yaml`, including the two files below in order;
  - `platform/create-outbox-event-table.sql`: today's columns plus R9's `tenant_id`, with
    `idx_outbox_event_unpublished` unchanged (one relay per database);
  - `platform/create-idempotency-key-table.sql`: today's columns plus R9's `tenant_id`, with
    `PRIMARY KEY (tenant_id, scope, idem_key)`.
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/idempotency/IdempotencyProperties.java`: add
  `@DefaultValue("{{schema}}.idempotency_key") @Pattern(regexp = "^[a-z_][a-z0-9_]*\\.idempotency_key$") String table`.
  `IdempotencyStore` on both stacks names `properties.table()` in its SQL, and its insert's conflict
  clause becomes `ON CONFLICT DO NOTHING`, which matches either table's key. Task 13 sets
  `elioo.idempotency.table=platform.idempotency_key` for the sample.

  Both platform SQL files:
  - enable RLS (`ENABLE ROW LEVEL SECURITY`; the owner is the migrator, so no `FORCE`);
  - create R9's two policies;
  - grant: outbox `INSERT` to `tenant_platform`, and `SELECT, UPDATE, DELETE` to `app_{{service}}`;
    idempotency `SELECT, INSERT, UPDATE` to `tenant_platform`, and `DELETE, SELECT` to
    `app_{{service}}`;
  - grant `USAGE` on the outbox's `seq` sequence to `tenant_platform`;
  - carry `COMMENT ON` stating the exception to §10 (P50, P44, P51).
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenantSchemaMigrator.java`;
  - `TenantMigrationPlan.java` (implements `MigrationPlan`; `@Primary` when tenancy is on; deploy
    only in this task);
  - `MigrationResult.java`.
- Create `S/kit/common/tenancy/src/integrationTest/java/{{rootPath}}/integration/TenantChangelogMigrationTest.java`.
  It takes over from `LiquibaseMigrationTest`, which Task 13 removes. It covers `appliesToTwoTenantSchemas`,
  `secondRunIsANoOp`, `everyTenantChangesetRollsBack`, and
  `platformAndRefAppliedOncePerDatabase`.
- Test: both stacks, `integration/tenancy/{MigrateTenantsIntegrationTest,PlatformRlsIntegrationTest}.java`.

**Interfaces (Produces):**

```java
public record MigrationResult(String tenantId, String service, String context, Status status, String error, Instant at,
        String database, int changesets, long millis) {
    public enum Status { SUCCEEDED, FAILED }                        // JSON "succeeded"/"failed"
    public String toEventJson(JsonMapper mapper);                    // exactly the contract's six fields
}
public final class TenantSchemaMigrator {
    public TenantSchemaMigrator(TenancyProperties tenancy, MigrateProperties migrate, String service);
    public int migrateShared(String alias);                          // ref/ (liquibase schema ref), then platform/ (liquibase schema platform), as migrator_<service>
    /** On one connection: SET ROLE tenant_owner; SET search_path TO <schema>, ref; tenant/ with liquibase schema <schema>;
     *  then REVOKE ALL ON databasechangelog, databasechangeloglock FROM <rw>, <ro>. Never throws: a failure is a FAILED result. */
    public MigrationResult migrateTenant(TenantRecord tenant);
}
public final class TenantMigrationPlan implements MigrationPlan {
    // deploy(): wait for the directory to catch up (elioo.migrate.directory-timeout, else exit 1); migrateShared for every alias,
    // each followed by MigrationSteps.afterDatabase(con, alias) (R19);
    // then migrateTenant for every non-REMOVED tenant with a placement for the context, at most `parallelism` at once;
    // migrateTenant runs MigrationSteps.afterTenantSchema(con, slug, schema) after RESET ROLE on its connection, inside its result
    // (a fixed pool of virtual threads behind a Semaphore); R7's lines; 0 when none failed, else 1.
}
```

- [ ] **Step 1: Write the failing tests:**
  - `MigrateTenantsIntegrationTest`:
    - `deployMigratesEverySchemaInItsDatabase` (alpha, beta and north-clinic on `shared-1`; delta
      on `own-1`);
    - `deployLogsOneLinePerSchemaAndASummary`; `tablesAreOwnedByTenantOwner` (`pg_tables.tableowner`);
      `tenantRoleCannotTouchChangelogTables` (`42501` as `_rw` on `databasechangelog`).
    - `parallelismIsRespected` (parallelism 2; a test `ChangelogRunner` hook records at most two at
      once);
    - `oneFailedSchemaFailsTheRunButNotTheOthers` (beta holds a conflicting table; exit 1, beta
      `FAILED`, the others `SUCCEEDED`);
    - `deployWaitsForTheDirectory` (a not-caught-up directory times out at 1 s with exit 1).
    - `stepsRunPerDatabaseAndPerSchema`: a recording `MigrationStep` sees `afterDatabase` once per alias
      (`shared-1`, `own-1`) and `afterTenantSchema` once per tenant schema, each after its tables exist;
    - `failingTenantStepFailsThatSchemaOnly`: a step throwing for `beta` makes beta `FAILED` with the
      exception's class name, the others `SUCCEEDED`, exit 1.
  - `PlatformRlsIntegrationTest`:
    - `tenantRoleSeesOnlyItsPlatformRows`: alpha and beta each insert an outbox row in their tenant
      transactions; a `SELECT` under alpha's role finds one;
    - `tenantCannotWriteAnotherTenantsId`: inserting `tenant_id='beta'` under alpha fails with
      `42501` (`WITH CHECK`);
    - `serviceJobsSeeAllRows`: as `app_meds` without a role, both rows are visible.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement. The kit's own tests set up the split themselves, through the Task 10/11
  test base. The sample's `--tenancy` render still uses the master changelog and start-up Liquibase
  until Task 13 switches it over, so this task leaves it green.
- [ ] **Step 4:** Run `--kit-only --tenancy`, then the full sample with and without `--tenancy`, on
  both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): changelogs split into tenant/ref/platform; platform tables with RLS; migrate deploy across tenant schemas (P51)`.

### Task 13: The sample runs on tenant schemas; ArchUnit rules for `ref` and tenant entities

**Files:**
- Modify both `TestTenancy.java`, adding:
  - `static void prepare(PostgreSQLContainer pg)`: the base version is a no-op. The layer's version
    creates `own_test`, runs `bootstrap.sql` in both databases, sets passwords for `app_meds` and
    `migrator_meds`, provisions the test tenants, and runs `TenantMigrationPlan.deploy()` statically
    through `TenantSchemaMigrator`.
  - `static List<String> schemasToClean(String defaultSchema)`: the base version returns
    `[defaultSchema]`. The layer's version returns every test tenant's schema plus `platform`.
  - In `properties`, the layer also registers the aliases, `platform-database=shared-1`,
    `app_meds` credentials and `elioo.migrate.*`.
- Modify both stacks' `AbstractIntegrationTest.java`:
  - the static block calls `TestTenancy.prepare(POSTGRES)` after `start()`;
  - `cleanDatabase` sweeps every schema of `schemasToClean(SCHEMA)` through its own superuser
    connection (`DriverManager` on `POSTGRES`), never the application's pool. Without tenancy this
    sweeps the same tables as today.
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `TenancyStartupCheck.java`. It refuses to start when any of these holds:
    - tenancy is on and `elioo.security.mode=trust-gateway`;
    - `spring.liquibase.enabled=true`;
    - `platform-database` is missing or not among the aliases;
    - `elioo.messaging.outbox-table` is not `platform.outbox_event`.
- Fill `REMOVES` with:
  - `src/main/resources/db/changelog/db.changelog-master.yaml`, `create-schema.sql`,
    `create-idempotency-key-table.sql` and `create-outbox-event-table.sql` (the messaging layer's);
  - `src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java`.
- Modify `tenancy.properties`:
  - `spring.liquibase.enabled=false` (R6);
  - `elioo.messaging.outbox-table=platform.outbox_event` and
    `elioo.idempotency.table=platform.idempotency_key`. Both tables fill `tenant_id` from the
    column default (R9), so the writers need no change;
  - `elioo.tenancy.platform-database=${TENANCY_PLATFORM_DATABASE:shared-1}`, with the `shared-1`
    alias read from `DB_JDBC_URL`, `DB_R2DBC_URL`, `DB_USERNAME`, `DB_PASSWORD` and
    `DB_POOL_MAX_SIZE`.
- Create `tests/sample/tenancy/apply.sh`. Each edit is anchored, as in messaging's `apply.sh`. It:
  - strips `schema = "meds", ` from `VitalSignEntity` and `VitalSignViewEntity`;
  - adds `@Transactional(readOnly = true)` to every read method of `VitalSignService` and
    `ApplyVitalSignChangeService` that lacks a transaction;
  - moves `create-vital-sign-table.sql` and `create-vital-sign-view-table.sql` to
    `db/changelog/tenant/`, removing the `meds.` prefix in their SQL;
  - writes their includes into `db.changelog-tenant.yaml`.
- Create `S/kit/{reactive,servlet}/tenancy/src/test/java/{{rootPath}}/TenancyArchitectureTest.java`
  with three rules:
  - `tenant_entities_name_no_schema`: a class annotated `@Table` whose `schema` is non-empty must
    have `schema = "ref"` (read by reflection on the annotation). Because: "a tenant entity resolves
    through search_path (P51)".
  - `ref_entities_are_read_only`: classes with `@Table(schema = "ref")` are not assignable to
    `BaseEntity` and are not the domain type of a `GenericRepository`. Because: "ref is written only
    by import jobs (P51)".
  - `tenant_use_cases_are_transactional`: public methods of classes in `..application.service..`
    are annotated `@Transactional`, or their class is (R12).
- Violation fixtures, each with `TENANCY`, `files/` and `EXPECT`:
  - `tests/sample/violations/common/tenant_entities_name_no_schema/`: a
    `vitalsign/adapter/out/persistence/entity/VitalSignNoteEntity.java` with
    `@Table(schema = "meds", name = "vital_sign_note")`.
  - `tests/sample/violations/common/ref_entities_are_read_only/`: a `DeviceCodeEntity` with
    `@Table(schema = "ref", …)` that implements `BaseEntity`.
  - `tests/sample/violations/common/tenant_use_cases_are_transactional/`: a
    `vitalsign/application/service/VitalSignCountService.java` with an un-annotated public read.

- [ ] **Step 1:** Write the three fixtures and `apply.sh`. Run the three
  `--violation … --tenancy` fixtures on both stacks. Expected: `FAIL … did not fire`. Run the full
  sample with `--tenancy` on both stacks. Expected: still ok, because nothing has switched yet.
  Then fill `REMOVES` and the properties and run it again. Expected: FAIL, because the integration
  tests now reach `no_tenant`.
- [ ] **Step 2:** Implement the `TestTenancy` seam, the `AbstractIntegrationTest` changes,
  `TenancyStartupCheck`, the properties and the ArchUnit class. Add a
  `TenancyStartupCheckTest` with:
  - `trustGatewayRefused`; `liquibaseAtStartupRefused`; `unknownPlatformDatabaseRefused`;
    `wrongOutboxTableRefused`.
- [ ] **Step 3:** Run the full sample with `--tenancy` and with `--tenancy --audit` on both stacks.
  Expected: ok. Every slice test passes on `t_alpha`, as `app_meds`, through tenant transactions.
- [ ] **Step 4:** Run the three fixtures on both stacks (expected: ok) and the plain, `--messaging`
  and `--audit` builds on both stacks (expected: ok, with the test counts unchanged).
- [ ] **Step 5:** Commit `feat(kit): the sample runs on tenant schemas; ArchUnit for ref and tenant entities (P51)`.

### Task 14: A `ref` read example in the templates

**Files:**
- Add to `tests/sample/values.env`: `Ref=DeviceModel`, `ref_table=device_model`,
  `ref-kebab=device-model` and `refCamel=deviceModel`. Document the four in `S/templates/README.md`.
- Create in `S/templates/common/tenancy/`:
  - `main/adapter/out/persistence/entity/{{Ref}}Entity.java`: a record with
    `@Table(schema = "ref", name = "{{ref_table}}")` and fields `id`, `code` and `label`;
  - `main/application/port/out/dto/{{Ref}}View.java`;
  - `resources/db/changelog/ref/create-{{ref-kebab}}-table.sql`, with `id uuid PRIMARY KEY`,
    `code text NOT NULL UNIQUE`, `label text NOT NULL`, `COMMENT ON` and `--rollback`;
  - `resources/db/changelog/ref/ref-include.yaml`.
- Create in `S/templates/<stack>/tenancy/` (`R2dbc` on reactive, `Jdbc` on servlet):
  - `main/adapter/out/persistence/repository/{{Ref}}{R2dbc|Jdbc}Repository.java`, a Spring Data
    `Repository<{{Ref}}Entity, UUID>` with `findByCode`;
  - `main/application/port/out/{{Ref}}ReadPort.java`;
  - `main/adapter/out/persistence/{{Ref}}PersistenceAdapter.java`;
  - `integrationTest/{{Ref}}ReadIntegrationTest.java`.
- Modify `scripts/build-sample.sh`. With `--tenancy` (not `--kit-only`), it lays down
  `templates/{common,<stack>}/tenancy/` like the messaging templates, and appends
  `ref-include.yaml` to `db.changelog-ref.yaml`.
- Modify `scripts/check-skill.sh` `check_templates`: the new placeholders must have values.

**Interfaces (Produces):**

```java
public interface {{Ref}}ReadPort {   // reactive: Mono<{{Ref}}View> findByCode(String code)
    Optional<{{Ref}}View> findByCode(String code);
}
```

- [ ] **Step 1: Write the failing template test** `{{Ref}}ReadIntegrationTest`:
  - `readsRefInsideTenantTransaction`: a row is seeded as `ref_writer` through the superuser
    connection, then read under alpha;
  - `sameRefRowForEveryTenant`: alpha and beta read the same row;
  - `refWriteIsDenied`: an insert through the application's routing pool under alpha fails with
    `42501`.
- [ ] **Step 2:** Run the full sample with `--tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Write the templates and the harness lines.
- [ ] **Step 4:** Run the full sample with and without `--tenancy` on both stacks. Expected: ok, and
  no `DeviceModel` file in a plain render.
- [ ] **Step 5:** Commit `feat(skill): ref read example beside the slice under tenancy (P51)`.

### Task 15: Migrate watch and reports on `platform.tenant-migration.v1`

**Files:**
- Create `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantMigrationReporter.java`.
- Modify `TenantMigrationPlan`:
  - `watches()` is true;
  - `watch()` follows R8, on the directory's `onChange`, one schema at a time per tenant; each schema's
    `MigrationStep.afterTenantSchema` (R19) runs before its result is reported;
  - after the deploy phase succeeds, watch touches `elioo.migrate.ready-file` (R22);
  - deploy also reports every schema's result.
- Modify `tenancy.properties`: `elioo.tenancy.migration-topic=platform.tenant-migration.v1` and
  `elioo.migrate.ready-file=${MIGRATE_READY_FILE:/tmp/elioo-migrate.ready}`.
- Test: both stacks, `integration/tenancy/MigrateWatchIntegrationTest.java`. It extends the
  messaging test base, with the Kafka source and a real `platform.tenant.v1`.

**Interfaces (Produces):**

```java
public final class TenantMigrationReporter {
    public TenantMigrationReporter(KafkaOperations<String, String> kafka, JsonMapper mapper, String topic);
    /** key "<slug>:<service>", header tenant-id=<slug>, value MigrationResult.toEventJson; waits for the ack (5 s),
     *  three tries 1 s apart; then throws ReportFailedException (deploy: exit 1; watch: retried every 10 s). */
    public void report(MigrationResult result);
}
```

- [ ] **Step 1: Write the failing tests** (`MigrateWatchIntegrationTest`):
  - `newProvisioningTenantIsMigratedAndReported`: provision `epsilon`'s schema and roles, then
    produce its `provisioning` record. Within 30 s its tables exist, and one `succeeded` record with
    key `epsilon:meds` arrives that validates against Task 1's schema.
  - `migrateReportsAndSuspendsAStuckSchema`: `epsilon`'s `databasechangeloglock` is held
    (`locked = true`), with `elioo.migrate.lock-wait=1s`. A `failed` record arrives whose `error`
    is a class name (Liquibase's lock exception) holding no space. The kit's part is the report;
    suspending is the registry's (plan 2).
  - `activeTenantIsNotRemigrated`: an `active` record changes nothing, and no report is made.
  - `movedPlacementIsMigrated`: a placement changes to `own-1`, and `own_test` gets the tables.
  - `watchReplayIsIdempotent` (Review Focus 5): restart watch over the same topic. Each
    `provisioning` tenant reports `succeeded` with `changesets=0` in the log, and no two migrations
    of one schema overlap (a recorder hook).
  - `deployReportsEverySchema`: deploy publishes one record per tenant schema.
  - `stepRunsBeforeTheReport` (plan 4's Review Focus 2): a recording `MigrationStep` for `epsilon` has
    returned before the `succeeded` record is produced (the step blocks on a latch; no record arrives until
    it is released).
  - `readyFileAfterDeployPhase`: the ready file is absent while the deploy phase runs and present after.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy` and the full sample with `--tenancy` on both stacks.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): migrate watch — new tenants migrated and reported on platform.tenant-migration.v1 (P51)`.

### Task 16: Identity-only tenancy, `elioo.tenancy.isolation=rls` (R20)

**Files:**
- Modify `TenancyProperties`: add `@DefaultValue("schema") @Pattern(regexp = "schema|rls") String isolation`.
- Modify `tenancy.properties`: `elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:schema}`.
- Modify, so each is present only with `isolation=schema` (`@ConditionalOnProperty(name =
  "elioo.tenancy.isolation", havingValue = "schema", matchIfMissing = true)`): both stacks'
  `TenancyDataConfig` and `TenantMigrationPlan`'s bean.
- Modify `TenantAdmission`: with `rls`, "no placement for the context" does not apply.
- Modify `TenancyStartupCheck`: with `rls`, only the `trust-gateway` and `spring.liquibase.enabled` rules
  apply.
- Modify `scripts/build-sample.sh`: the modifier `--tenancy-rls`, with `--kit-only` or the default mode.
  It lays down the layer as `--tenancy` does but skips `REMOVES`, `REPLACES` and
  `tests/sample/tenancy/apply.sh`, and appends `elioo.tenancy.isolation=rls` to
  `application.properties`. Log suffix `-messaging-tenancy-rls`, ok line `…+messaging+tenancy-rls`. The
  lay-down is a function, `lay_tenancy_layer <svc> <stack> schema|rls`, which plan 4's
  `--analytics-service --tenancy` calls with `rls`.
- Test: both stacks, `integration/tenancy/RlsIsolationIntegrationTest.java`. Both stacks'
  `AbstractTenancyIntegrationTest` pin `elioo.tenancy.isolation=schema`, so the layer's schema tests pass
  unchanged in a `--tenancy-rls` render.

**Interfaces (Produces):** `elioo.tenancy.isolation` (`schema` | `rls`), env `ELIOO_TENANCY_ISOLATION`;
`lay_tenancy_layer`; `--tenancy-rls`.

- [ ] **Step 1: Write the failing tests** (`RlsIsolationIntegrationTest`, `isolation=rls`, file directory):
  - `rlsIsolationStartsWithoutPlacements`: the context has no `TenantRoutingDataSource` (reactive:
    `TenantRoutingConnectionFactory`) and no `TenantMigrationPlan`; the plain `MigrationPlan` is
    `SingleSchemaMigrationPlan`;
  - `tenantWithoutPlacementIsAdmitted`: a tenant with no placement for the context answers 200, and
    `TenantContext.current()` is its slug inside the route;
  - `unknownTenantIsStillNotReady` (R3) and `suspendedIsStill403`.
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement, including `--tenancy-rls`.
- [ ] **Step 4:** Run `--kit-only --tenancy`, `--kit-only --tenancy-rls` and the full sample with
  `--tenancy` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): identity-only tenancy — elioo.tenancy.isolation=rls (P51, for P52)`.

### Task 17: Tenant export: the `export` run mode and `export` commands in watch (R21)

**Files:**
- Modify `S/kit/common/gradle/libs.versions.toml`: `awssdk` (the audit service's version) and
  `awssdk-s3`, applied only from `tenancy.gradle` (`implementation`).
- Create in `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/`:
  - `ExportDestination.java` (`file:` and `s3://`), `TenantExporter.java`, `ExportRunner.java`;
  - `TenantCommandListener.java` and `TenantCommandResult.java`.
- Modify `MigrateModeEnvironment` (Task 8): `elioo.export` sets the same six properties.
- Modify `tenancy.properties`: `elioo.export.destination=${ELIOO_EXPORT_DESTINATION:}`,
  `elioo.tenancy.command-topic=platform.tenant-command.v1`,
  `elioo.tenancy.command-result-topic=platform.tenant-command-result.v1`.
- Tests: `S/kit/common/tenancy/src/test/.../ExportDestinationTest.java`; both stacks,
  `integration/tenancy/TenantExportIntegrationTest.java` (messaging test base; MinIO as a plain container,
  as the audit service's `S3DigestDestinationIntegrationTest` runs it).

**Interfaces (Produces):**

```java
public final class ExportDestination {
    public static ExportDestination parse(String value);     // "file:/dir" | "s3://bucket/prefix"; else IllegalArgumentException naming the setting
    public String write(String key, Path zip);                // never overwrites (an existing key -> IllegalStateException "exists"); returns the location
}
public final class TenantExporter {
    /** As migrator_<service>, for the tenant's schema in this service's context: one <table>.csv per table of
     *  t_<slug> (pg_tables, Liquibase's two excluded; COPY … TO STDOUT WITH (FORMAT csv, HEADER)), plus
     *  manifest.json {"tenantId","service","context","commandId","createdAt","files":[{"name","rows","sha256"}]};
     *  zipped to <slug>/<commandId>/<service>-<context>.zip. ref and platform rows are never exported. */
    public Exported export(String tenantId, UUID commandId, ExportDestination to);
    public record Exported(String location, String sha256 /* hex, of the zip */, long bytes) {}
}
// ExportRunner: ApplicationRunner for --elioo.export=<slug> [--elioo.export.out=<dest>] (default elioo.export.destination);
//   a fresh UUIDv7 commandId; exit 0, 1 (failed or no placement for the context), 2 (usage: bad slug, no destination, no tenancy).
// TenantCommandListener: watch mode only; a plain KafkaConsumer on thread "elioo-tenant-commands", group "<service>-tenant-commands";
//   kind "export" for a tenant placed in this context -> TenantExporter, then one result (key "<slug>:<service>", header tenant-id)
//   on platform.tenant-command-result.v1 as plan 2 R4, failures as status "failed" with the exception's class name;
//   any other kind, or a tenant not placed here: ignored. The offset is committed after the result is acked.
```

The service's KafkaUser needs Read on `platform.tenant.v1` and `platform.tenant-command.v1` (group
`<service>-tenant-commands`) and Write on `platform.tenant-migration.v1` and
`platform.tenant-command-result.v1` (plan 2 I9). §18 states it (Task 23); the demo users are plan 3's.

- [ ] **Step 1: Write the failing tests:**
  - `ExportDestinationTest`: `parsesFileAndS3`, `refusesOtherSchemes`, `keyIsSlugCommandServiceContext`.
  - `TenantExportIntegrationTest`:
    - `exportRunModeWritesTheZipAndExits0`: `alpha`'s probe rows are the only rows in `tenant_probe.csv`;
      the manifest's sha256s match; nothing from `beta`, `ref` or `platform`;
    - `exportCommandIsAnsweredInWatch`: a `kind:"export"` command for `alpha` gives one result that
      validates against Task 1's result schema, with `location`, `sha256` equal to the file's, and `bytes`;
    - `removeAuditCommandIsIgnored`; `tenantNotPlacedHereIsIgnored`;
    - `exportNeverOverwrites`: the same `commandId` again is a `failed` result;
    - `s3DestinationUploads` (MinIO).
- [ ] **Step 2:** Run `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --tenancy` and the full sample with `--tenancy` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): tenant export — run mode and export commands answered in watch (P51)`.

### Task 18: Idempotency and cache scoped by tenant

**Files:**
- Modify `IdempotencyStore.java` on both stacks:
  - the purge runs once per alias through `TenantDatabases` when that bean exists, else as today;
  - claim, replay and complete rely on R9: the column default fills `tenant_id`, and row-level
    security limits every read to the current tenant. No tenant appears in the store's SQL.
- Modify `CachedLookup.java` (servlet) and `ReactiveCachedLookup.java`: the internal key becomes
  `record ScopedKey<K>(String tenantId, K key)`, with the tenant read from `TenantContext` (`null`
  without one).
- Tests:
  - both stacks: `core/cache/{CachedLookupTest,ReactiveCachedLookupTest}` gain a `TenantScope`
    nested class;
  - both stacks: `S/kit/<stack>/tenancy/src/integrationTest/.../tenancy/TenantIdempotencyIntegrationTest.java`.

- [ ] **Step 1: Write the failing tests:**
  - `cacheKeyIsTenantScoped`: the same key under alpha, then beta, loads twice. Under alpha twice,
    it loads once.
  - `noTenantKeepsTodaysCache`: with no tenant, the key is shared as before.
  - `idempotencyKeyDoesNotReplayAcrossTenants`: the same subject and the same `Idempotency-Key`
    under alpha, then beta, both create (201, two different ids). A repeat under alpha replays
    alpha's id.
  - `platformIdempotencyRowCarriesTenant`: `tenant_id` is `alpha`.
  - `purgeRunsOnEveryDatabase`: expired keys in `shared-1` and `own-1` are both deleted.
  - Existing `IdempotencyStoreTest`/`IdempotencyIntegrationTest` stay green without tenancy.
- [ ] **Step 2:** Run `--kit-only` and `--kit-only --tenancy` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only`, the full sample, and both with `--tenancy`, on both stacks.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): idempotency keys and cache entries scoped by tenant (P51)`.

### Task 19: Kafka: the tenant header and key, consumers in the header's tenant, DLT, relay per database

**Files:**
- Create in `S/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/`:
  - `EventKey.java`, in the messaging layer because it works with and without tenancy;
  - `MissingTenantException.java`.
- Modify `CloudEventHeaders.java`: add `TENANT_ID = "tenant-id"`.
- Modify `OutboxEventFactory.eventsFor`. It takes the tenant through the existing
  `Supplier<Map<String,String>> traceHeaders`, a second supplier, `Supplier<Optional<String>> tenant`.
  With a tenant:
  - the key is `<slug>:<uuid>`;
  - the headers add `tenant-id`;
  - `OutboxEvent` gains `String tenantId`, null without one.
- `OutboxWriter.java` is unchanged: the column default fills `tenant_id` (R9). `OutboxEvent.tenantId`
  feeds only the key and the header.
- Modify `MessagingConfig.java` on both stacks. With a `TenantDatabases` bean, there is one
  `OutboxStore`, `RelayLock` and `OutboxRelay` per alias. The lock connection uses that alias's
  JDBC URL; the reactive pool's factory uses that alias's pool.
- Modify `DeadLetters.java`: `MissingTenantException` is poison with no retries.
- Modify `TransientFailures.java`: an `AppException(TENANT_NOT_READY)` is transient.
- Modify `RepublishRunner.java` on both stacks. With a `TenantDirectory`, each republisher runs once
  per non-`REMOVED` tenant with a placement, inside `TenantContext.open(slug)`.
- Create `S/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantRecordInterceptor.java`,
  registered on the listener container factory by `TenancyConfig`.
- Modify both stacks' `{{Source}}ChangeListener.java` template: read the id with
  `EventKey.parse(record.key()).id()`.
- Tests:
  - `S/kit/common/messaging/src/test/.../EventKeyTest.java`;
  - `OutboxEventFactoryTest` gains `tenantStartsTheKeyAndIsAHeader` and `noTenantKeepsTodaysKey`;
  - both stacks: `S/kit/<stack>/tenancy/src/integrationTest/.../tenancy/TenantMessagingIntegrationTest.java`.

**Interfaces (Produces):**

```java
public record EventKey(String tenantId, UUID id) {
    public static EventKey parse(String key);   // "<slug>:<uuid>" or "<uuid>"; else InvalidEventException("key")
    public String value();
}
public final class TenantRecordInterceptor implements RecordInterceptor<String, String> {
    /** Reads tenant-id; a valid slug opens TenantContext (closed in afterRecord); none or invalid →
     *  MissingTenantException, which the error handler sends to the DLT at once. If the container does not route an
     *  interceptor's exception to the error handler (the DLT test decides), the check moves into a
     *  MessagingMessageConverter subclass with the same exception. */
    @Override public ConsumerRecord<String, String> intercept(ConsumerRecord<String, String> record, Consumer<String, String> consumer);
}
```

On reactive, the listener's `block()` captures the thread-local into the Reactor context (Task 2's
accessor), so the use case's transaction sees the tenant.

- [ ] **Step 1: Write the failing tests:**
  - `EventKeyTest`:
    - `parsesTenantKey` (`north-clinic:0193…` → `north-clinic` and the UUID); `parsesPlainKey`;
      `refusesGarbage`.
  - `TenantMessagingIntegrationTest`:
    - `outboxRowCarriesTenant`: an alpha change has `tenant_id=alpha`, header `tenant-id: alpha`,
      and key `alpha:<id>`.
    - `consumerWritesIntoHeaderTenant`: a record with `tenant-id: beta` lands in `t_beta.probe_view`
      and not in `t_alpha`.
    - `kafkaMessageWithoutTenantGoesToDlt`: there is one DLT record at once, with no retries; its
      error-class header is `MissingTenantException`.
    - `tombstoneWithTenantKeyDeletesInThatTenant`.
    - `relayRunsOncePerDatabase`: rows in `shared-1` and `own-1` are both sent.
    - `republishRunsPerTenant`: two tenants with one entity each give two outbox rows, each with its
      own tenant.
    - `unknownTenantHeaderRetriesUntilTheDirectoryHasIt`: `TENANT_NOT_READY` is transient, so the
      partition pauses; after `directory.apply(epsilon)` the record applies.
  - The messaging templates' listener tests stay green, plain and with `--tenancy`.
- [ ] **Step 2:** Run `--kit-only --tenancy` and `--kit-only --messaging` on both stacks. Expected:
  fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only --messaging`, the full sample with `--messaging`, `--audit` and
  `--tenancy`, on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): Kafka carries the tenant — header, key, consumer tenant, DLT, relay per database (P51)`.

### Task 20: The audit event carries the tenant

**Files:**
- Modify `S/kit/common/messaging/src/main/java/{{rootPath}}/core/audit/AuditEvent.java`:
  - add `String tenantId` as the last component;
  - `key()` becomes `<tenantId>:` + today's key when a tenant is set.
- Modify `AuditEventFactory.java`: it takes `Supplier<Optional<String>> tenant` and sets it.
- Modify `AuditOutbox.java` on both stacks: the outbox row carries the `tenant-id` header and the
  `tenant_id` column (through Task 19's writer).
- Modify `S/kit/common/messaging/src/test/resources/audit/audit-event-v1.json`: add
  `"tenantId": null`. It is an optional field, so this is not a breaking change (P50).
- Tests:
  - `AuditEventContractTest`: `tenantIdRoundTrips` and `keyStartsWithTenant`;
  - `AuditEventFactoryTest`: `tenantFromContext`;
  - both stacks' `AuditOutboxIntegrationTest`: `auditRowCarriesTenantUnderTenancy`, run only in the
    tenancy render (`@EnabledIf` on `TestTenancy.defaultTenant()`).

Activity records come from the gateway (§17), so their tenant field is plan 3's.

- [ ] **Step 1:** Write the failing tests.
- [ ] **Step 2:** Run `--kit-only --messaging` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the full sample with `--audit`, and with `--audit --tenancy`, on both stacks.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): audit events carry the tenant; one chain per tenant and service downstream (P51)`.

### Task 21: Per-tenant flag override (client side)

**Files:**
- Modify `S/kit/common/src/main/java/{{rootPath}}/core/flags/FlagEngine.java`: `isOn(feature,
  caller)` reads `tenant.<caller.tenantId()>.<feature>` first (R11).
- Modify `Ff4jFlagProvider.java`: `contextOf(caller)` adds the attribute `tenantId`, and evaluation
  passes it to the engine.
- Create `S/kit/common/src/main/java/{{rootPath}}/core/flags/TenantFlagProperty.java`.
- Tests:
  - `FlagEngineTest` gains a `TenantOverride` nested class;
  - `Ff4jFlagProviderTest` gains `contextCarriesTenant`;
  - both stacks: the `FeatureGateIntegrationTest` gains `routeFlagOffForOneTenantOnly`.

**Interfaces (Produces):**

```java
public final class TenantFlagProperty {
    public static String name(String tenantId, String feature);    // "tenant.<slug>.<feature>"
    public static Optional<Boolean> parse(String value);           // "true"/"false" (case-insensitive); other → empty, DEBUG line
}
```

- [ ] **Step 1: Write the failing tests:**
  - `tenantPropertyOverridesGlobalOn`; `tenantPropertyOverridesGlobalOff`; `otherTenantKeepsGlobal`;
    `noTenantKeepsGlobal`; `unparsableValueKeepsGlobal`; `contextCarriesTenant`.
  - `routeFlagOffForOneTenantOnly`: the WireMock flags server serves the global flag on and
    `tenant.beta.<route flag>=false`. Alpha gets 200, beta gets 503 `FEATURE_DISABLED`.
- [ ] **Step 2:** Run `--kit-only` on both stacks. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` and the full sample, with and without `--tenancy`, on both stacks.
  Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): a flag can be switched for one tenant through an ff4j property (P51)`.

### Task 22: Migrate time across 300 tenant schemas (T§6a)

**Files:**
- Create `S/kit/servlet/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateScaleIntegrationTest.java`,
  `@Tag("scale")`. The servlet stack alone is enough: the migrator is stack-neutral JDBC.
- Modify `S/kit/common/tenancy/gradle/tenancy.gradle`:
  - `integrationTest` excludes the tag `scale`;
  - a task `migrateScale` runs it only, with `-Pschemas` (default 300) and `-Pparallelism` (a comma
    list, default `1,4,8,16`).
- Modify `elioo.migrate.parallelism`'s default in both `application.properties` to the value Step 2
  picks.

- [ ] **Step 1:** Write the test. It:
  - provisions N schemas `t_s001…t_s300` on one database;
  - runs `TenantMigrationPlan.deploy()` once per parallelism value, against fresh schemas each time
    (the slice's tenant changelog plus the ref example);
  - prints `scale: schemas=<n> parallelism=<p> ms=<total> p50=<ms> p95=<ms>`;
  - asserts that every schema succeeded.
- [ ] **Step 2:** Run it from the rendered sample:
  `bash scripts/build-sample.sh --stack servlet --tenancy`, then
  `cd build/sample && ./gradlew :services:meds:migrateScale`. Check `df -h .` first; if free disk is
  under 5 GB, stop.

  Pick the default: the smallest parallelism whose total is within 10% of the fastest, and never
  more than the migrator pool's `maxPoolSize`. Record the four lines for P51's `Measured:` line
  (Task 24).
- [ ] **Step 3:** Set the default, then run the full sample with `--tenancy` on both stacks.
  Expected: ok, with the scale test not run.
- [ ] **Step 4:** Commit `test(kit): migrate time across 300 tenant schemas; default parallelism from it (P51)`.

### Task 23: Guide §18 and the changes to §6, §9, §10, §16 and §17; kit README; SKILL.md

**Files:**
- Create `S/guide/18-tenancy.md`, `## 18. Tenancy`, with sections: When to use it; The tenant in a request (claims,
  `Caller`, tenant and platform routes, R5); Access modes, the service's side; Placement and pools; The tenant
  transaction (the three statements, why reads are transactional); Fail closed (what INHERIT FALSE does and does not
  protect against: injection stays prevented by parameterized queries); `ref` and `platform`; Migrations and the
  migrator (deploy, watch, R7's report and exit codes, `MigrationStep`, the watch ready file, expand then
  contract); Identity-only tenancy (`elioo.tenancy.isolation=rls`); Export (R21: the run mode, the commands, the
  zip); Kafka (and each tenancy service's KafkaUser rights, Task 17); Cache, idempotency, flags and audit;
  Readiness; Telemetry; The tenant registry and How many realms (each with one line pointing to
  `platform/tenant-registry/README.md`; plan 2 fills both subsections); Moving a tenant to its own database (runbook: suspend, dump, restore, update the
  placement, resume); Tests to copy (the eleven T§5.9 names and where each lives); Reactive; Servlet; Rules (each
  badged and naming its check: the three ArchUnit rules, the route check, `TenancyStartupCheck`, admission, the
  Convention lines).

  "Placement and pools" names the database bootstrap SQL
  (`kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql`, and plan 2's
  `platform/tenant-registry/docker/context-db-bootstrap.sql` after it for `tenant_provisioner`) and every alias
  setting: `elioo.tenancy.platform-database`, `elioo.tenancy.databases.<alias>.{jdbc-url,r2dbc-url,username,
  password,max-pool-size}`, the `shared-1` defaults from `DB_*`, and `MIGRATOR_DB_USERNAME`/`MIGRATOR_DB_PASSWORD`.
- Modify `S/guide/06-inbound.md`: `Caller.tenantId`; tenant and platform routes; the modes as a service sees them;
  `X-Subject-Ref`; one paragraph stating both exceptions to "no machine identity" (P42 option b, P51 api-client).
- Modify `S/guide/09-persistence.md`: under tenancy, entities name no schema and `ref` entities keep
  `@Table(schema = "ref")`; every repository call runs in a transaction; the `platform` tables; idempotency's key
  `(tenant_id, scope, idem_key)`. The two **Convention** rules that say "names the schema" gain "(without tenancy; §18)".
- Modify `S/guide/10-liquibase.md`: the split folders; the `migrate` run mode, which exists without tenancy too
  (`LIQUIBASE_AT_STARTUP`); expand then contract becomes binding.
- Modify `S/guide/16-messaging.md`: header `tenant-id`, key `<slug>:<id>`, `EventKey`; a missing tenant goes to the
  DLT; one relay per database; republish runs per tenant.
- Modify `S/guide/17-audit-and-activity.md`: the audit event carries `tenantId`; chains are per (tenant, service),
  in streams named `<slug>/<topic>:<partition>` (plan 2 R7; a record without `tenant-id` keeps today's stream);
  a tenant's removal is recorded in `audit.tenant_removal` and as a `TENANT_STREAMS_REMOVED` row in the `console`
  stream (plan 2 I7); `auditor` is per tenant, `platform-auditor` spans tenants; activity records carry the
  tenant, at the gateway.
- Modify `S/kit/README.md`:
  - a "What goes where" row for `common/tenancy/**`, `reactive/tenancy/**` and `servlet/tenancy/**`:
    copied only by a multi-tenant service, needs the messaging layer, the appends, `REMOVES` and
    `REPLACES`, and the bootstrap SQL;
  - a "Since P51" line, which also covers the base-kit pieces: `Caller.tenantId`, `TenantContext`,
    `SubjectRef`, `core/migrate`.
- Modify `S/SKILL.md`: the file list names `18-tenancy.md`.
- Modify `scripts/check-skill.sh`:
  - add `## 18. Tenancy` to the heading list;
  - add `guide_phrases 18`:
    `TenantContext|SET LOCAL search_path|WITH INHERIT FALSE|no_tenant|platform.tenant.v1|platform.tenant-migration.v1|platform.tenant-command.v1|--elioo.migrate=deploy|--elioo.export|MigrationStep|elioo.tenancy.isolation=rls|X-Subject-Ref|TENANT_NOT_READY|tenant_entities_name_no_schema|tenantRegistry|accepted: P51`;
  - add `<slug>/<topic>:<partition>` to `guide_phrases 17`;
  - add `18-tenancy.md` to SKILL.md's required phrases.

- [ ] **Step 1:** Make the check-skill changes. Run `bash scripts/check-skill.sh guide skill`.
  Expected: FAIL naming `18-tenancy.md`.
- [ ] **Step 2:** Write §18 and the edits, then run `python3 scripts/rules-index.py > S/RULES.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: all ok.
- [ ] **Step 4:** Commit `docs(skill): guide §18 tenancy; §6, §9, §10, §16, §17; kit README; SKILL.md (P51)`.

### Task 24: Final verification, RULES and P51

**Files:**
- Modify `S/decisions.md`. Add `## P51 Multi-tenancy: schema per tenant, three access modes` in the
  P50 entry's format:
  - `Status: accepted`, `Decided: 2026-12-08`, `Proposed: 2026-12-08`;
  - `Evidence`, `Today`, `Change` (T§3's table in one paragraph, plus R1–R22 by number and title),
    `Cost` and `Lean: accept`;
  - `Guide section: 6, 9, 10, 16, 17, 18`;
  - `Spec: docs/superpowers/specs/2026-12-08-multi-tenancy-design.md`;
  - `Versions:` json-schema-validator (Task 1) and `postgres:17-alpine`;
  - `Measured:` Task 22's lines and the chosen default;
  - `Accepted limitation:` a kit bug that sets the wrong tenant is covered by tests, not by the
    database; injection can run `SET ROLE`.

  Set `## Next id:` to `P52`.
- `S/RULES.md`, regenerated.

- [ ] **Step 1:** Run each of these and record each `ok` line. Expected: all ok.
  ```bash
  df -h .                                                     # ≥ 5 GB free, else stop
  bash scripts/check-skill.sh all
  bash scripts/build-sample.sh
  bash scripts/build-sample.sh --stack servlet
  bash scripts/build-sample.sh --tenancy
  bash scripts/build-sample.sh --stack servlet --tenancy
  bash scripts/build-sample.sh --audit --tenancy
  bash scripts/build-sample.sh --stack servlet --audit --tenancy
  bash scripts/build-sample.sh --kit-only
  bash scripts/build-sample.sh --stack servlet --kit-only
  bash scripts/build-sample.sh --kit-only --tenancy-rls
  bash scripts/build-sample.sh --stack servlet --kit-only --tenancy-rls
  for r in route_is_neither_tenant_nor_platform public_route_is_a_tenant_route tenant_entities_name_no_schema \
           ref_entities_are_read_only tenant_use_cases_are_transactional; do
    bash scripts/build-sample.sh --violation $r; bash scripts/build-sample.sh --stack servlet --violation $r; done
  ```
- [ ] **Step 2:** Run `python3 scripts/rules-index.py > S/RULES.md`, write P51, and run
  `bash scripts/check-skill.sh all` again. Expected: ok.
- [ ] **Step 3:** Check for names. Run `grep -rniE` over the diff (`git diff main --stat`, then the
  files) for check-skill's forbidden-name list, and for any employer, client or product name.
  Expected: none.
- [ ] **Step 4:** Check the spec's coverage. Every T§5.9 test name exists on both stacks:
  `grep -rl "<name>" S/kit | wc -l` ≥ 2 for each, except
  `callerTenantHeaderIsIgnored`, whose gateway half is plan 3's.
- [ ] **Step 5:** Commit `docs(skill): P51 accepted; RULES regenerated`.

---

## Self-review notes

Coverage: T§5.1 (Tasks 2, 4, 6, 7), T§5.3 kit side (3), T§5.4 (9–15, 18), T§5.5 readiness (5), T§5.6 step 2 export,
service side (17), T§5.7 kit rows (Kafka and read models 19, audit 20, activity 23 guide only, idempotency and cache
18, flags 21, telemetry 2 and 6), T§5.8 kit, guide, decisions, harness (1, 23, 24), T§5.9 (9, 10/11, 15, 18, 19, 2),
T§6a (22). For plan 4: `MigrationStep` (8, 12, 15) and `isolation=rls` (16). Not here (contract): the registry and
the drop of tenant schemas, the gateway, the demos and their KafkaUsers, the realm count.
