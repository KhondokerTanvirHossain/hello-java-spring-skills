# kit

Files a **new** project copies on day one, so the rules the guide marks **Enforced (kit)** are
true from the first commit. An existing repo does not get the kit: its own build and `core/`
stay as they are, and the guide applies to the code written in it.

**Status: proven by `scripts/build-sample.sh`.** The script renders this kit (and the
templates) into a sample service and runs `./gradlew build` on it: unit, architecture and
integration tests (Postgres in Testcontainers), coverage, Checkstyle and Spotless. `--kit-only`
builds the kit alone, as a new project on day one. A failure there is a kit bug to fix here.

## What goes where

The kit is split in folders a new project gets two of: `common/` (what compiles against
neither stack) and its stack's folder (`reactive/` or `servlet/`). Both land in the same paths; a
file is in one folder only.

| Kit file | Copy to | Guide |
|---|---|---|
| `common/gradle/settings.gradle` | `settings.gradle` | §1 |
| `common/gradle/build.gradle` | `build.gradle` (root) | §2 |
| `reactive/gradle/service.build.gradle`, `servlet/gradle/service.build.gradle` | `services/<service>/build.gradle` (single module: merge into the root build) | §2 |
| `common/gradle/libs.versions.toml` | `gradle/libs.versions.toml` | §2 |
| `reactive/gradle/integration-test-suite.gradle`, `servlet/gradle/integration-test-suite.gradle` | `gradle/integration-test-suite.gradle` (applied by the service build) | §2, §11 |
| `common/gradle/spotless.gradle` | `gradle/spotless.gradle` (applied by the root build) | §12 |
| `common/gradle/wrapper/gradle-wrapper.properties` | `gradle/wrapper/` (then `gradle wrapper` once, for the jar and scripts) | §2 |
| `reactive/config/checkstyle/checkstyle.xml`, `servlet/config/checkstyle/checkstyle.xml`, `common/config/checkstyle/domain-checkstyle.xml` | `config/checkstyle/` (`domain-checkstyle.xml` is the `checkstyleDomain` task's) | §5, §12 |
| `common/config/otel/collector.yaml` | `config/otel/collector.yaml` (mounted by compose's `otel-collector`) | §7, §12 |
| `common/src/main/resources/*`, `reactive/src/main/resources/*`, `servlet/src/main/resources/*` | the service's `src/main/resources/` | §6, §7, §12 |
| `common/src/main/resources/db/changelog/*` | the service's `src/main/resources/db/changelog/` (the master changelog and the two kit changesets: the schema and `idempotency_key`) | §10 |
| `common/src/main/java/{{rootPath}}/{{Application}}.java` | the service's root package | §4 |
| `common/src/main/java/{{rootPath}}/core/**`, `reactive/src/main/java/{{rootPath}}/core/**`, `servlet/src/main/java/{{rootPath}}/core/**` | the service's `src/main/java/<root path>/core/` | §4, §6, §7, §8, §9, §15 |
| `common/src/main/java/{{rootPath}}/core/migrate/*`, `common/src/main/resources/META-INF/spring.factories` | the service's `core/migrate/` (part of `core/**` above) and `src/main/resources/META-INF/`: the migrate run mode (P51), `--elioo.migrate=deploy` applies the changelogs as the migrator (`elioo.migrate.*`, a login of its own) and exits (0, 1 when one failed, 2 on a usage error), with one INFO line per schema. `MigrationStep` beans run after each database's changelogs, in `@Order` order, on the migrator's connection; `@NotMigrating` keeps a scheduled job, a lifecycle or a runner out of such a run, and out of a tenant export run (the kit's own carry it; put it on a service's own). `spring.factories` registers `MigrateModeEnvironment`, which switches the web server, start-up Liquibase, Kafka, flags and audit off when `elioo.migrate` or `elioo.export` is set, and makes beans lazy | §10, §12 |
| `common/src/main/java/{{rootPath}}/core/flags/*`, `reactive/src/main/java/{{rootPath}}/core/flags/*`, `servlet/src/main/java/{{rootPath}}/core/flags/*` | the service's `core/flags/` (part of `core/**` above): the local ff4j snapshot (`FlagEngine`) and its refresher, the OpenFeature provider, the route gate (`FeatureGateMapping`, plus `FeatureGate` on reactive or `FeatureGateInterceptor` on servlet), `@Unreleased`, `FeatureSwitches`, `FlagsProperties` (`elioo.flags.*`), `FlagRegistration` and `FlagRegistrar` (registration with the flags server, `platform/flags-server/`: the document and its schedule, P47) | §15 |
| `reactive/src/test/java/{{rootPath}}/ArchitectureTest.java`, `servlet/src/test/java/{{rootPath}}/ArchitectureTest.java` | `src/test/java/<root path>/` | §5 |
| `common/src/test/java/{{rootPath}}/core/**`, `reactive/src/test/java/{{rootPath}}/core/**`, `servlet/src/test/java/{{rootPath}}/core/**` | `src/test/java/<root path>/core/`: the unit tests of `core/`; without them a new project misses the coverage floor | §11 |
| `common/src/test/resources/archunit.properties` | `src/test/resources/`: lets the placement rules match nothing on day one | §5 |
| `common/src/test/resources/flags/*` | `src/test/resources/flags/`: ff4j-webapi 3.0.0 JSON, as its features, group and properties endpoints answer, read by `FlagEngineTest` and the stack's flag refresher test (WireMock) | §11, §15 |
| `common/src/integrationTest/java/{{rootPath}}/integration/**`, `reactive/src/integrationTest/java/{{rootPath}}/integration/**`, `servlet/src/integrationTest/java/{{rootPath}}/integration/**` | `src/integrationTest/java/<root path>/integration/`, with its `security/` folder (signed test tokens, the test decoder, the security tests), its `flags/` folder (the route gate's test, the same questions on both stacks, §15), its `idempotency/` folder (the Idempotency-Key's test on a probe route and table it creates and drops, the same questions on both stacks), its `base/` folder on both stacks (the base layer's own test, locking reads included, on a probe table it creates and drops), its `telemetry/` folder on both stacks (the export and propagation tests: OTLP to a stand-in Collector, and `traceparent` and `userId` baggage to a stand-in downstream), and the database-unavailable and page-size tests | §6, §9, §10, §11 |
| `common/.github/workflows/ci-cd.yml`, `common/Dockerfile`, `reactive/docker-compose.yml`, `servlet/docker-compose.yml` | repo root (the image builds from the repository root) | §6, §12 |
| `common/messaging/**`, `reactive/messaging/**`, `servlet/messaging/**` | copied only by a service that publishes or consumes, to the same paths without `messaging/` (`gradle/messaging.gradle`, `core/messaging/`, `messaging.properties`, the `outbox_event` changeset), plus three appends: `apply from: rootProject.file('gradle/messaging.gradle')` to the service's `build.gradle`, `spring.config.import=classpath:messaging.properties` to its `application.properties`, and an include of `db/changelog/create-outbox-event-table.sql` at the end of the master changelog. A service without messaging carries none of it | §16 |
| `common/tenancy/**`, `reactive/tenancy/**`, `servlet/tenancy/**` | copied only by a service that serves tenants (P51; it also takes the messaging layer), to the same paths without `tenancy/` (`gradle/tenancy.gradle`, `tenancy.properties`, the tenant event JSON Schemas and examples under `src/test/resources/tenancy/`, `TenantEventSchemasTest`), plus two edits: `apply from: rootProject.file('gradle/tenancy.gradle')` appended to the service's `build.gradle`, and `classpath:tenancy.properties` added to the `spring.config.import` line messaging wrote. A DBA runs the bootstrap SQL, `src/main/resources/db/tenancy/bootstrap.sql` (copied with the layer), once per database as a superuser before the first deploy: the logins `app_<service>` and `migrator_<service>` (quoted identifiers in every SQL file of the layer, so a service whose name holds a `-`, such as `health-record`, works; a DBA quotes them too: `ALTER ROLE "app_health-record" PASSWORD ...`), the roles `tenant_owner`, `ref_writer`, `ref_reader` and `tenant_platform`, the schemas `no_tenant`, `ref` and `platform`. The layer's `REMOVES` and `REPLACES` list the kit files it may delete or overwrite (the only exception to "a layer never replaces a kit file"); neither list is copied; both are applied for `elioo.tenancy.isolation=schema`, the default (a schema per tenant). Its changelogs are split (`db/changelog/tenant/`, applied to every tenant schema as `tenant_owner`; `ref/` and `platform/`, once per database, `platform/` holding the outbox and idempotency tables with a `tenant_id` and row-level security), and a migrate run applies them through `TenantMigrationPlan` (`TenantSchemaMigrator`): it waits for the tenant directory, then migrates every database, then every placed tenant schema `elioo.migrate.parallelism` at once, one `Migrated: tenant=...` line each. The tenant export (R21: `TenantExportConfig`) is the same kind of run: `--elioo.export=<slug> [--elioo.export.out=<dest>]` (`ExportRunner`) writes the tenant's schema of the service's context, read as the migrator (`TenantExporter`), as `<slug>/<commandId>/<service>-<context>.zip` (one `<table>.csv` per table and `manifest.json`) to `elioo.export.destination` (`file:/dir` or `s3://bucket/prefix`, `ExportDestination`, never overwriting) and exits 0, 1 or 2; a watch answers `kind:"export"` commands on `platform.tenant-command.v1` with one `TenantCommandResult` each on `platform.tenant-command-result.v1` (`TenantCommandListener`). A service with identity-only tenancy (`elioo.tenancy.isolation=rls`, R20: the tenant directory, readiness, admission and the caller's tenant, while it keeps one schema and isolates rows itself) copies the layer the same way and makes the same two edits, with three differences: it applies neither `REMOVES` nor `REPLACES` (the master changelog and its changesets stay, and so does the base kit's `TestTenancy`, which serves identity-only tenancy); it deletes every block from `# --- isolation=schema only` to `# --- end isolation=schema only` in the copied `.properties` files (the platform outbox and idempotency tables, the pools per database, the migrate report); and in `tenancy.properties` it changes the default to `elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:rls}`. Setting `elioo.tenancy.isolation=rls` in `application.properties` does nothing: the imported `tenancy.properties` outranks it (the environment variable outranks both). `TenancyStartupCheck` refuses `rls` with `elioo.tenancy.platform-database` set or a `platform.` outbox or idempotency table, naming the setting; `--elioo.migrate=deploy` applies the master changelog as the migrator's login (`SingleSchemaMigrationPlan`), whose database it owns, and `--elioo.export` is refused as a usage error (exit 2: no placements to export). `scripts/build-sample.sh --tenancy-rls` lays a service down this way (`lay_tenancy_layer <svc> <stack> rls`). A service without tenancy carries none of it | §18 |
| `common/analytics/**`, `reactive/analytics/**`, `servlet/analytics/**` | copied only by a service that publishes to analytics (P52), to the same paths without `analytics/` (`gradle/analytics.gradle`, `Allowlist`, `CdcPublication`, the migrate step `CdcMigrationStep` with its `CdcConfig`, per stack the migrate-run test `MigrateAnalyticsIntegrationTest`, and the tests `AnalyticsAllowlistTest`, `ChangelogSchema`, `ChangelogSchemaTest`, `AllowlistTest`), except `identifying-columns.txt`, which goes to `src/test/resources/analytics/`; plus the DBA's addendum `src/main/resources/db/analytics/bootstrap-analytics.sql`, run after plan 1's tenancy bootstrap (or after creating the migrator login when there is no tenancy): it gives `migrator_<service>` (a quoted identifier there, as in the tenancy bootstrap, so a service whose name holds a `-` works; a DBA's own statements quote it too: `ALTER ROLE "migrator_health-record" ...`) `CREATE` on the database (publication), `CREATEROLE` (the `cdc_<service>` login and its password) and `REPLICATION` or `rds_replication` with `ADMIN OPTION` (two marked alternatives); the cost is a wider deploy-time credential, and the stricter DBA-created login and publication is recorded in its header. `analytics/tenancy/**` (the deploy test over tenant schemas, `MigrateAnalyticsTenancyIntegrationTest`) is copied only with schema-isolated tenancy. The harness (`build-sample.sh --analytics`) makes these edits: `apply from: rootProject.file('gradle/analytics.gradle')` appended to the service's `build.gradle`; `classpath:analytics.properties` added to the one `spring.config.import` line; the heartbeat changelogs included, as `create-platform-schema.sql` and `create-cdc-heartbeat-table.sql` appended to the service master without tenancy or with identity-only tenancy (`rls`), or, with schema-isolated tenancy, `create-cdc-heartbeat-table.sql` and `enable-cdc-heartbeat-row-level-security.sql` appended to `platform/db.changelog-platform.yaml`; and the sample's `allowlist.yaml` and `allowlist.lock` put under `src/main/resources/analytics/`. The service's own `src/main/resources/analytics/allowlist.yaml` and `allowlist.lock` are not kit files. A service without analytics carries none of it. Rules: GUIDE §19 | P52 |
| `core/audit/*` in `common/messaging/`, `reactive/messaging/`, `servlet/messaging/`, and `core/audit/*` test files and `audit/audit-event-v1.json` under `common/messaging/src/test/` | part of the messaging layer above, so copied with it and never to a plain service: the audit event model (`AuditEvent`, `AuditEventFactory`, `AuditDiff`, `@AuditSecret`, `@AuditSubject`), per stack `AuditOutbox` (records one outbox row per event in the caller's transaction), `AuditJob`, `AuditConfig` and `AuditStartupCheck`; `elioo.audit.*` lives in `messaging.properties`, off by default. Only the outbound messaging adapters may use `AuditOutbox` (ArchUnit `audit_outbox_only_in_messaging_adapters`) | §17 |

The interim `core/` is the base layer until the shared starters exist (GUIDE §3). When a
second service needs it, the package moves into `shared/` as it is.

## Placeholders

Same as `templates/README.md`, plus:

| Placeholder | Means | Example |
|---|---|---|
| `{{platform}}` | Root project name of a multi-module repo | `elioo-platform` |
| `{{Application}}` | The `@SpringBootApplication` class | `MedsApplication` |
| `{{date}}` | The day the project starts, in the schema changeset's id | `2026-11-21` |
| `{{role}}` | In `application.properties`: every role segment the service's routes use, comma-separated (`elioo.security.roles`, GUIDE §6) | `patient,doctor` |

`{{root}}` also appears inside `checkstyle.xml` (the inline fully-qualified type rule, with
dots escaped as `\.`) and `ArchitectureTest.java`.

## Differences from the source repos, on purpose

- `GenericRepository` extends Spring Data's `Repository` marker, not `R2dbcRepository`:
  `findById`/`findAll` skip the soft-delete filter, so they are not in the API.
  `findLiveById` replaces the id lookup.
- `update(id, fields)` resolves every key through the entity mapping and updates live rows
  only; the filter-based mass update is gone (P10).
- On the servlet stack the same base layer runs on Spring Data JDBC: reads through
  `JdbcAggregateTemplate` with the same live-row `Criteria`, `update(id, fields)` as one
  `UPDATE` built with `JdbcClient` from the entity mapping, and every sort property checked
  against the mapping (Spring Data JDBC writes an unmapped one into `ORDER BY` unquoted,
  behind a character check only).
- `core/config/HttpClientConfig` gives every outbound adapter one pool on Reactor Netty, named
  `elioo-http-client` and sized by `elioo.http-client.*` (`HttpClientPool`, shared): the servlet
  stack as a `RestClient.Builder`, the reactive stack as the connector behind Boot's
  `WebClient.Builder`. `PoolSettingsCheck` refuses to start when that pool or the database pool is
  not set on purpose (§9 pool rule).
- `IWebFilter` logs header names, never values (P1). `GlobalExceptionHandler` logs status,
  code and path, never the message or stack (P2, P9); only the last-resort handler for an
  exception nothing caught logs the stack trace.
- No base service, base use case, base controller, base adapter or base port.
- Checkstyle and Spotless keep the source rules, plus the team's decisions of 2026-11-21: a
  wider blocking-call rule, `checkstyleDomain` (no `@Data`/`@Setter`/`@NoArgsConstructor` in
  `domain/` and `dto/`), and the ArchUnit rules for D2, D5, D7, D16 and P14. Every one has a
  violation fixture in `tests/sample/violations/` that must fail the build.
- New since the team review: `core/security` (D4), `core/logging` (D17, D18), `Ids` (D10),
  `AuditingConfig` (D11), `ClockConfig` (D2), `docker-compose.yml` (D4, D13); `HooksConfig` is
  gone (D18). Since P41: `core/flags` (feature flags, §15).
- Reactive pool rule (P36): the reactive stack sets the database pool and the outbound client pool
  on purpose, from environment variables with stated defaults in `application.properties`, and
  `PoolSettingsCheck` refuses to start without them, as on the servlet stack.
- Page cap (P39): a `size` above 100 answers 400 `FIELD_INVALID` naming `size`; the servlet
  `max-page-size` and the reactive resolver's `setMaxPageSize(100)` stay as a second net.
- Reads across owners (P40): the base layer has `selectAcrossOwnersByCriteria` and
  `countAcrossOwnersByCriteria` (live rows only, sort allow-list applied), and the locking reads
  `findByIdForUpdate` and `findOwnedForUpdate` refuse to run outside a transaction.
- Roles come from `elioo.security.roles-claim`, a claim name or a dotted path
  (`realm_access.roles`); each role is stripped and upper-cased with `Locale.ROOT`.
- `core/idempotency` (P44): the `Idempotency-Key` header on a create, kept in `idempotency_key`
  with a `lock_timeout` of `'5s'`, expired after `elioo.idempotency.ttl` (24h). The table is
  `elioo.idempotency.table` (`<schema>.idempotency_key`; `platform.idempotency_key` with tenancy, P51).
- `core/cache` (P45): the cached outbound client; every cache sets `max-size` and
  `expire-after-write` or the service refuses to start; errors and empty results are never cached.
- Since P50: `core/messaging` (event messaging on Kafka, §16), opt-in under `messaging/`: the event
  envelope and headers, the `outbox_event` changeset, `elioo.messaging.*` (off by default:
  `MESSAGING_ENABLED`, with one WARN at start-up while off) and the Kafka producer and consumer
  settings.
- Since P46: `core/audit` (the audit trail, §17), inside the messaging layer: audit events as outbox rows in
  the caller's transaction (`AuditOutbox`), `elioo.audit.*` (off by default; on with messaging off
  refuses start-up).
- Since P51: multi-tenancy (§18), opt-in under `tenancy/` (`core/tenancy`, the split changelogs, the
  bootstrap SQL, `REMOVES` and `REPLACES`; it needs the messaging layer). The base kit gains pieces
  that exist for it and are inert without it: `Caller.tenantId` (`null` without tenancy),
  `TenantContext` (per stack, in `core/security`), `SubjectRef` (`X-Subject-Ref`), `RouteTenancy`
  (read by `RouteRoleCheck`), `TenantClaimsConverter`, `TenantJwtAuthenticationToken`,
  `KitJwtConverter` and `CodedAuthenticationException`, `core/config/DatabaseAliases` with
  `DatabaseAliasesCondition`, `core/config/TenancyFile`, `core/migrate` (the migrate run mode, which
  also serves a service without tenancy, §10; `ExportRefusal` refuses `--elioo.export` there), and the
  integration tests' `TestTenancy` seam. `UserIdBaggage` drops inbound `tenantId` baggage as it drops
  `userId`, with tenancy or without. Tenancy also scopes cache entries by tenant, and the flag
  engine reads a per-tenant override (`tenant.<slug>.<feature>`). The branch that brings P51,
  `feat/tenancy-analytics`, merges to `main` only after plans 2 and 3 (registry, gateway) have
  landed on it: §17 and §18 describe their behaviour.
