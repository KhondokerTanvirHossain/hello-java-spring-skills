# Tenancy (P51) and analytics (P52): shared names for the four plans

This build has four plans. This file fixes the names they share, so a plan written alone still
fits the others. If a plan and this file disagree, this file wins. If this file and a spec
disagree, the spec wins, and the plan records a ruling.

Specs:
- `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md` (P51, "T§");
- `docs/superpowers/specs/2026-12-08-analytics-cdc-design.md` (P52, "A§").

## The plans and their order

| # | Plan file | Owns | Runs |
|---|---|---|---|
| 1 | `2026-12-08-tenancy-kit.md` | the kit's tenancy layer on both stacks, the `migrate` run mode with `MigrationStep`, `isolation=rls`, the services' export, the sample harness's `--tenancy`/`--tenancy-rls`, guide §18 and the §6/§9/§10/§16/§17 changes, P51 in `decisions.md` | first |
| 2 | `2026-12-08-tenant-registry.md` | `platform/tenant-registry`; the four `platform.tenant*` topic manifests; the Keycloak overlay per realm and with organizations; per-tenant flags in `platform/flags-server`; per-(tenant, service) chains in `platform/audit`; dropping tenant schemas; the realm-count measurement | after plan 1 (a parallel worktree is allowed once plan 1's Task 1 has landed the event schemas; it merges plan 1 again before its Task 5 and Task 16) |
| 3 | `2026-12-08-gateway-tenancy.md` | gateway modes, platform route groups, tenant resolution, status, mode mismatch, per-tenant rate limit, header rules; the demo services' KafkaUsers; then the tenancy demos (`docker-compose.tenancy.yml`; tenants `acme`, `beta`, `hosp`, `partner`), the `--up` tenancy smoke and `tenant_token` | after plans 1 and 2 |
| 4 | `2026-12-08-analytics-cdc.md` | the allowlist and its test, the migrator's publication work, Kafka Connect, `platform/analytics`, the `analytics` service kind, the analytics demos and smoke (with the tenancy layer), guide §19, P52 in `decisions.md` | last |

All work happens on one feature branch, `feat/tenancy-analytics`, cut from `main`, in the worktree
`../hjss-worktrees/tenancy-analytics`. Plan 2 may use a second worktree on
`feat/tenant-registry`, merged back before plan 3 starts.

Merge gate: `feat/tenancy-analytics` merges to `main` only after plans 2 and 3 have landed on it
(guide §17 and §18 describe their behaviour in the present tense).

## Switches and run modes

- `elioo.tenancy.enabled` (default `false`). Off means today's behaviour, byte for byte.
- Tenancy is an optional kit layer like messaging. It needs the messaging layer, because the
  tenant read model comes from Kafka. Package `core/tenancy/`.
- The `migrate` run mode exists **with and without tenancy** (P52 needs it in single-tenant
  systems):
  `java -jar app.jar --elioo.migrate=deploy` applies changelogs and exits;
  `--elioo.migrate=watch` applies them, then stays up for new tenants (tenancy only).
  The app itself no longer runs Liquibase at start-up when the migrator is in use
  (`spring.liquibase.enabled=false` in the app profile; the migrator enables it).
  Watch touches `elioo.migrate.ready-file` (default `/tmp/elioo-migrate.ready`) once its deploy phase
  succeeded; that is its health check.
- `MigrationStep` (`core/migrate/`): `afterDatabase(Connection, alias)` (alias `main` without tenancy) and
  `afterTenantSchema(Connection, tenantId, schema)`, run on the migrator's connection before a result is
  reported. Plan 4's CDC publication is one.
- `elioo.tenancy.isolation` = `schema` (default) or `rls`: `rls` keeps identity, admission and the
  directory, and drops placements and tenant transactions (plan 4's analytics service).
- Export: `java -jar app.jar --elioo.export=<slug> [--elioo.export.out=<dest>]`, and `kind:"export"`
  commands answered in watch. Destination `ELIOO_EXPORT_DESTINATION` (`file:/dir` or `s3://bucket/prefix`),
  object `<slug>/<commandId>/<service>-<context>.zip` with `manifest.json` and one `<table>.csv` per tenant
  table. The registry, not the services, drops a tenant's schemas and roles.

## Database names

| Name | Meaning |
|---|---|
| `t_<slug>` | tenant schema; `-` in the slug becomes `_` |
| `t_<slug>__<context>_rw`, `t_<slug>__<context>_ro` | tenant roles per bounded context (roles are cluster-wide) |
| `app_<service>` | the pool's login; default `search_path` = `no_tenant`; tenant roles granted `WITH INHERIT FALSE, SET TRUE` |
| `migrator_<service>` | the migrator's login; member of `tenant_owner` |
| `tenant_owner` | owns tenant schemas; `ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA t_x` grants to `_rw`/`_ro` |
| `tenant_provisioner` | the registry's role that creates schemas and roles; services never hold it |
| `ref_writer` | writes the `ref` schema (import jobs) |
| `no_tenant` | empty schema, the fail-closed default |
| `ref` | shared reference data, one per context database |
| `platform` | infrastructure tables per database: `outbox_event`, `idempotency_key`, any inbox or quarantine tables, and (P52) `cdc_heartbeat`; each with `tenant_id` when tenancy is on; RLS keyed by `current_setting('app.tenant')` |
| `cdc_<service>` | P52 replication login: `REPLICATION`, `SELECT` on allowlisted tables, write on `platform.cdc_heartbeat` only |
| `analytics_<service>` | P52 publication and replication slot name |

Tenant transaction, first statements:
`SET LOCAL search_path TO t_<slug>, ref; SET LOCAL ROLE t_<slug>__<context>_rw|_ro; SET LOCAL app.tenant = '<slug>';`

Postgres minimum: **17** (images `postgres:17-alpine`, Testcontainers included; today's
`postgres:16-alpine` test images move to 17 in plan 1 Task 1).

Liquibase changelog folders: `db/changelog/tenant/`, `db/changelog/ref/`, `db/changelog/platform/`.

## Identity names

- Token claims: `tenant_id` (the slug), `tenant_mode` (`realm`, `organization` or `api-client`).
- `Caller` becomes `record Caller(String userId, Set<String> roles, String tenantId)`;
  `tenantId` is `null` when tenancy is off. In `api-client` mode `userId` is `ref:<opaque id>`.
- Header `X-Subject-Ref`: `[A-Za-z0-9._-]{1,128}`.
- Slug: `[a-z][a-z0-9-]{1,30}`.
- Roles: `platform-admin` (registry), `analytics-viewer`, `analytics-admin`, `auditor` (per
  tenant), `platform-auditor` (across tenants).
- Keycloak: tenant realm `t-<slug>`; API client `api-<slug>` (client credentials only); organization
  alias = slug; the one gateway client id and secret in every tenant realm, with
  `<origin>/login/oauth2/code/tenant-<slug>` and `<origin>/` per host. The gateway's registration id is
  `tenant-<slug>`. `elioo.tenancy.issuer-base` ends in `/realms/`; a realm issuer is it plus the record's
  `identity.realm`. Introspection carries `tenant_id`, `tenant_mode` and, in the shared realm,
  `organization` (alias → `{"id"}`).
- Log and MDC key `tenantId` (`MDCKeys.TENANT_ID`), in the kit and the gateway's copy.

## Error codes (added to the kit's `ErrorCode`; the gateway takes them through its drift-checked copy, and its `error-codes.txt` is unchanged)

| Code | Status |
|---|---|
| `TENANT_NOT_READY` | 503, `Retry-After: 5` |
| `TENANT_SUSPENDED` | 403 |
| `TENANT_MODE_MISMATCH` | 403 |

A tenant route with no tenant stays 401 `AUTH_REQUIRED`. An unknown tenant is 401 `AUTH_REQUIRED` **at
the gateway**; **inside a service** (its read model lags) it is 503 `TENANT_NOT_READY` (T§5.2, T§6). A
`removed` tenant is 401 in both.

## Kafka

- Message header `tenant-id`; message key `<slug>:<id>`. No tenant on a tenancy consumer → DLT.
- `platform.tenant.v1`: compacted, key = slug, value JSON
  `{"id","name","modes":[..],"identity":{"realm","organizationId","clientIds":[..]},"hosts":[..],
  "placements":{"<context>":{"database":"<alias>","schema":"t_<slug>"}},"status","plan",
  "offboarding":{"exportRequired":true,"graceDays":90,"dataRetentionDays":0,"auditRetention":"with-data"},
  "limits":{"requestsPerSecond":<int>},"updatedAt"}`.
  `status` is one of `provisioning`, `active`, `suspended`, `offboarding`, `removed`.
- `platform.tenant-migration.v1`: key `<slug>:<service>`, value
  `{"tenantId","service","context","status":"succeeded"|"failed","error","at"}`.
- `platform.tenant-command.v1`: key slug, value `{"commandId","tenantId","kind":"export"|"remove-audit","at"}`;
  `platform.tenant-command-result.v1`: key `<slug>:<service>`, value
  `{"commandId","tenantId","kind","service","context","status","location","sha256","bytes","error","at"}`.
  Both delete, 7 days, 6 partitions. Only the registry writes commands.
- JSON Schemas for all four live in `kit/common/tenancy/src/test/resources/tenancy/` (plan 1 Task 1);
  the registry (plan 2) tests its output against the same files.
- Plan 2 creates the four topic manifests; no other plan does. A tenancy service's KafkaUser: Read on
  `platform.tenant.v1` (no group) and `platform.tenant-command.v1` (group `<service>-tenant-commands`),
  Write on `platform.tenant-migration.v1` and `platform.tenant-command-result.v1`. The gateway's: Read on
  `platform.tenant.v1` only.
- P52: `cdc.<context>.<table>` (7-day retention), `cdc.signal.<service>`, and Connect's own
  `connect.configs`, `connect.offsets`, `connect.status`.

## Readiness

A service or gateway with tenancy on is not ready until it has read `platform.tenant.v1` to the
end once. Health indicator name: `tenantRegistry`.

## Analytics names (P52)

- Allowlist: `src/main/resources/analytics/allowlist.yaml` (format A§5.2). Kit test:
  `AnalyticsAllowlistTest`. Identifying-column list: `kit/common/analytics/identifying-columns.txt`.
- Analytics service: `analytics/sources.yaml`; analytics database `analytics`, schemas `raw` and
  `report`; tables `raw.<context>_<table>`; RLS GUC `app.tenant`; the service's login owns no
  `raw` or `report` table.
- HMAC SMT class: `com.elioo.analytics.smt.HmacHash`, in `platform/analytics/smt/`.
- `platform/analytics/render-connector.sh <allowlist> <service> <context> [--tenancy]`.
