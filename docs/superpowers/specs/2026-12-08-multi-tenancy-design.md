# Multi-tenancy (P51) — design

Status: approved by Tanvir, 2026-12-08
Part of: the second platform round. This design comes first. Topic 1, several databases per bounded
context and a service with more than one connection, and topic 3, analytics through Debezium and
Kafka, build on it and come next.
Depends on:
- guide §6 (`Caller`, routes) and §9 (persistence, transactions);
- auth contract P48 and the Keycloak overlay;
- gateway P49;
- messaging P50, read models P45, audit P46, idempotency P44, flags P41/P47, telemetry P42/P43.

## 1. Intent

The product is sold to customers who are tenants. Today they are mostly software teams, each with
its own doctors, its own EHR and its own data. Later they will include hospitals.

Each tenant's clinical data must never be visible to another tenant. Each tenant's data must be
exportable, restorable and deletable on its own. A hospital may require its own database.

Each person belongs to exactly one tenant (Tanvir). A doctor who works for two tenants is two
separate people, two accounts, possibly with the same email.

Some customers will not sign in at all. They buy API access, maybe with an MCP server later, and
send their doctors as opaque ids. The system keeps their data under those ids and never learns who
the doctors are.

What success looks like:
- a new tenant is created with one call to the registry and is usable minutes later;
- every service reads and writes only that tenant's schema, without any tenant code in its use
  cases;
- a query that forgets the tenant fails instead of reading another tenant's rows;
- a tenant that leaves gets an export, and its data, realm and audit chain are gone after the grace
  period;
- a hospital moves to its own database with no code change.

## 2. Goals, non-goals, anti-goals

Goals:
- Schema per tenant on shared databases for hundreds of tenants, and a database of its own for a
  tenant that needs one. The code is the same for both.
- Three access modes, configurable per system and mixed per gateway route group (§5.2).
- Tenant lifecycle with a per-tenant offboarding policy (§5.6).
- Shared reference data (SNOMED codes, drug lists) beside tenant data.
- Both stacks.

Non-goals:
- The MCP server sold with the API. It is its own piece later; it reuses mode 3.
- Billing and plans beyond a `plan` field on the tenant record.
- Cross-tenant analytics. That is topic 3, which sees all tenants by design and is governed there.
- Row-level security with a `tenant_id` column for thousands of tenants. It is ruled out for now
  (§4); the design leaves room for it as a later tier.
- Moving a tenant between placements while it is live. A move is an offline runbook step (§7).

Anti-goals:
- Any path where one tenant's request reads or writes another tenant's rows, even through a
  hand-written query, a reused connection, a cache hit, a Kafka message or a replayed idempotency
  key.
- A tenant taken from anything a caller sends: a header, a path, a query parameter or a body field.
- Connection pools that grow with the number of tenants.
- An offboarded tenant whose data still exists after its policy says it must be gone.

## 3. Decided with Tanvir (2026-12-08)

| Question | Decision |
|---|---|
| Who the tenants are | customers: software teams now, hospitals later |
| How many | hundreds |
| Data isolation | a schema per tenant on shared databases; its own database for a tenant that needs it; same code |
| Is a person shared across tenants? | no: a person belongs to one tenant; the same human in two tenants is two people |
| How callers reach a tenant | configurable: three modes (§5.2), mixed per route group |
| Offboarding | configurable per tenant; default export, then delete after a grace period |
| One tenant, several modes? | yes: a tenant lists its modes |
| Audit trail when a tenant leaves | configurable per tenant; default: it leaves with the tenant (exported with its proof, then deleted) |
| Shared data | yes: SNOMED codes, drug lists and the like, beside tenant data |

## 4. Approaches considered

**Isolating tenant data:**
- **A schema per tenant, with a database of its own as an upgrade: chosen.**
  - Strong isolation, and Postgres grants make it database-enforced.
  - Backup, restore and delete per tenant is one schema.
  - Cost: migrations run once per schema, which is fine for hundreds of tenants.
- *Shared tables with a `tenant_id` column and row-level security.* Cheapest at thousands of
  tenants. But isolation depends on a policy always being on, and restoring or deleting one tenant
  is a filtered job. Kept as a possible later tier, not built.
- *A database per tenant for everyone.* Strongest isolation, but hundreds of databases, each with
  pools, is the cost and connection problem the anti-goals exclude. Kept for tenants that need it.

**Tenant identity:**
- **Configurable modes: chosen**, because Tanvir has real cases for each:
  - a realm per tenant, for separate identities;
  - one realm with Keycloak organizations, where the tenant is chosen after login;
  - an API client per tenant, with no sign-in.
- *Organizations only.* It cannot hold the same email twice in one realm, so it fails the "same
  human, two people" case.
- *A realm per tenant only.* It fails the case where the tenant is chosen after sign-in, and
  API-only customers.

**Reaching the tenant's schema:**
- **One pool per database, with `SET LOCAL search_path` and `SET LOCAL ROLE` per transaction:
  chosen.**
- *A pool per tenant.* Hundreds of tenants × services × replicas exceeds `max_connections`.
- *Schema-qualified queries built per tenant.* Every query would carry tenant code, and a missed
  one leaks.

## 5. The design

### 5.1 The tenant in a request

- `Caller` gains `tenantId` (a short slug, `[a-z][a-z0-9-]{1,30}`, immutable) and keeps `subject`
  and `roles`.
- **The tenant is a claim in the token itself.** It is the claim `tenant_id`, set by Keycloak, so
  a service reads it after verifying the token locally, as today. The gateway relays the caller's
  own token unchanged; it never mints a token or adds a tenant header.
  - In `realm` mode, a hardcoded-claim mapper in each tenant realm sets the claim. The overlay adds
    it, and the service checks that the claim matches the realm in the issuer.
  - In `organization` mode, the claim is Keycloak's active-organization claim, mapped to
    `tenant_id`.
  - In `api-client` mode, a hardcoded-claim mapper on that customer's client sets the claim.
- The kit builds `Caller` from verified credentials only, as today. The service gets the tenant
  from the gateway-verified token (§5.2), never from a header, a path, a query or a body. A request
  to a tenant route with no tenant is 401 `AUTH_REQUIRED`.
- **Tenant routes and platform routes.**
  - A service declares which of its routes are tenant routes; this is the default.
  - Platform routes serve shared reference data or operations and need no tenant.
  - `RouteRoleCheck` refuses a start where a route is neither. This mirrors how `public` routes are
    declared today.
- **The tenant travels with everything** (§5.7):
  - the log field `tenantId`, and a `tenant.id` span attribute;
  - the W3C baggage `tenantId`, for logging only and never trusted. The token wins, as with
    `userId`.

### 5.2 Access modes at the gateway

A system configures its route groups. Each group names one mode. **A tenant may use several modes**
(Tanvir): for example, a hospital whose staff sign in and whose own system calls the API. The tenant
record (§5.5) lists its modes, and the gateway refuses a token on a route group whose mode is not
one of them, with 403 `TENANT_MODE_MISMATCH`. Where a tenant's API clients live:
- a tenant in `realm` mode keeps them in its own realm;
- a tenant in `organization` or `api-client` mode only keeps them in the shared realm, with the
  tenant set by the client's mapper.

| Mode | Route group example | Identity | How the gateway gets the tenant |
|---|---|---|---|
| `realm` | `/api/**` on `<tenant>.<domain>` | a Keycloak realm per tenant; users exist only there | the token's issuer must be a known tenant realm; the tenant is the realm's tenant; the gateway introspects against that realm |
| `organization` | `/api/**` on the shared host | one realm; a user is a member of one or more organizations; after sign-in the user picks one, and the token carries the active organization | the active-organization claim; the gateway checks the user's membership through introspection |
| `api-client` | `/partner/**` | an OAuth client per customer (client credentials, or `private_key_jwt`); this client credential is the "API key" sold | the client's tenant, from the registry; the subject is the opaque doctor id in `X-Subject-Ref` (§5.3) |

In every mode:
- **One tenant per request.** The gateway checks the token's `tenant_id` against the tenant known
  for its issuer and client in the registry copy, and refuses a mismatch with 401. It strips any
  `X-Tenant`, `tenantId` baggage or similar a caller sends.
- **Tenant status.** The gateway checks the tenant's status from its own copy of the registry. A
  tenant that is `suspended` or `offboarding` gets 403 `TENANT_SUSPENDED`. A tenant it does not
  know gets 401.
- **Rate limits** gain a per-tenant layer, between the per-IP and per-user layers.
- **Sign-in in `realm` mode.**
  - The tenant comes from the host (`acme.<domain>`, or a hospital's own domain mapped in the
    registry). The BFF sends the browser to that realm.
  - Mobile: one app asks for the tenant code once, then uses that realm.
  - A tenant-code page on the shared host is an option for systems without subdomains.
- **Sign-in in `organization` mode.**
  - Sign-in is the same for everyone. If the user belongs to more than one organization, the user
    picks one after sign-in, using Keycloak's organization selection. The tenant is active only
    after that choice.
  - Switching tenant is a new sign-in, not a header.
- **Services keep verifying tokens locally** as the second layer (P48/P49).
  - The issuer allowlist becomes the registry's list of realm issuers in `realm` mode, or the
    single realm otherwise.
  - The kit reads the tenant from the claim the gateway relays and checks it against the issuer.

### 5.3 Pseudonymous subjects (mode `api-client`)

- **The subject.**
  - The customer's client sends each doctor as an opaque id in `X-Subject-Ref`, up to 128
    characters of `[A-Za-z0-9._-]`.
  - The gateway accepts that header only on `api-client` route groups and only from a client token.
    It is stripped everywhere else.
  - The subject is `ref:<opaque id>`, scoped to the tenant.
- **What the service stores.** The service stores what it knows about that doctor keyed by
  `(tenant, subject ref)`, under its own UUIDv7 id. It never stores a name or other identifying
  detail unless the customer sends it as data.
- **Audit, activity and logs** carry the opaque ref.
- **How the service trusts the header.** A service accepts `X-Subject-Ref` only together with a
  verified token whose client is an `api-client` tenant's client (claim `tenant_mode=api-client`,
  set by the same mapper). With any other token the header is ignored and the call is logged once
  as a WARN. This is the same pattern as `trust-gateway` headers: the header names who is acting,
  and the token proves the client may say so.
- **Roles.** The client's roles come from its realm roles. The opaque doctor has no roles of its
  own; it acts with the client's roles.
- This replaces "no client credentials between services" for this one case, as P42 option b did
  for internal services. The guide states both exceptions together.

### 5.4 Data placement and database access

- **Placement.**
  - Each tenant has, per bounded context, a placement: the database (a JDBC/R2DBC URL alias such
    as `shared-1` or `acme-db`) and the schema (`t_<tenant>`, with `-` turned into `_`).
  - Placements live in the registry (§5.5). Services read them from their own copy (§5.7) and
    never call the registry during a request.
- **Pools.** A service has one connection pool per database it holds tenants on. Database aliases
  map to connection settings in config.
- **The tenant transaction.** The kit opens every tenant transaction, servlet or reactive, read or
  write, and as its first statements runs:
  ```sql
  SET LOCAL search_path TO t_acme, ref;   -- tenant schema, then the shared reference schema
  SET LOCAL ROLE t_acme__clinic_rw;      -- or t_acme__clinic_ro in a read-only transaction
  ```
  Both end with the transaction, so a pooled connection carries nothing to the next request.
- **Reads also run in a transaction** (`readOnly`), so they get the tenant's schema and role. The
  kit's use-case template already opens one per use case; the rule extends it to every repository
  call.
- **Fail closed.**
  - The pool's login user is `app_<service>`.
  - Its default `search_path` is an empty schema, `no_tenant`.
  - It holds no grants on tenant tables except through `SET ROLE`.
  - A query outside a tenant transaction therefore fails with "relation does not exist".
- **Database-enforced isolation.**
  - Each tenant has, per context, the roles `t_<tenant>__<context>_rw` and `_ro`, with grants on
    its own schema only. The context is in the name because Postgres roles are cluster-wide.
  - `app_<service>` holds those roles **without inheriting them**: `GRANT … TO app_x WITH INHERIT
    FALSE, SET TRUE` (Postgres 16+; the kit's minimum). It can `SET ROLE` to them, but has no
    privilege of its own.
  - A hand-written query that names another tenant's schema therefore fails on permissions. A test
    proves the grant form.
  - **What this protects against:** query bugs, and a wrong or forgotten tenant. It does not
    protect against SQL injection, which could run `SET ROLE` itself. Injection stays prevented by
    the existing rule that every query is parameterized.
  - The residual risk, a kit bug that sets the wrong tenant, is covered by tests (§5.9).
- **Infrastructure tables live in one schema per database, not per tenant.** The outbox,
  idempotency keys, processed-message records and quarantine live in the `platform` schema of each
  database, with a `tenant_id` column.
  - They are written in the tenant's own transaction, on the same connection, so the write stays
    atomic with the business write. Tenant roles have `INSERT` on them and `SELECT` only where the
    kit needs it.
  - Row-level security on those tables, keyed by `SET LOCAL app.tenant`, is the second layer.
  - Relays and cleanup jobs read one table per database instead of polling hundreds of schemas.
  - Idempotency's key becomes `(tenant_id, scope, idem_key)`.
- **Read-only on R2DBC is kit code.** Spring does not apply it per transaction, so the kit itself
  switches to the `_ro` role, and the cancelled-chain test covers it.
- **Shared reference data.**
  - It lives in a fixed schema per context, `ref`. It is readable by every tenant role and
    writable only by `ref_writer`, the role of import jobs.
  - Entities on shared tables keep today's `@Table(schema = "ref", name = …)`.
  - Tenant entities name no schema. ArchUnit enforces both, and a violation fixture covers each
    side.
  - A service may read `ref` and write a tenant's tables in one transaction.
- **A database of the tenant's own.** The placement names that database. The service gets one more
  pool from config, with the same roles inside. A system may have hospitals, each with its own
  pool. Pool size per dedicated database is part of the tenant's onboarding (P36 rule).
- **Platform-only tables**, for example the registry's own, live in a named platform schema and do
  not use tenant transactions.
- **Migrations.**
  - Liquibase changelogs are split into `tenant/` (applied to every tenant schema), `ref/` and
    `platform/` (each applied once per database).
  - **Credentials.** Migrations run as `migrator_<service>`, a credential only the migrator holds,
    never the application. Tenant schemas are owned by `tenant_owner`, and `migrator_<service>` is
    a member of it. `ALTER DEFAULT PRIVILEGES FOR ROLE tenant_owner IN SCHEMA t_x` grants every new
    table to `t_x__<context>_rw` and `t_x__<context>_ro`, so a new table needs no grant of its own.
  - **The migrator is the service's own image in `migrate` run mode, single replica.**
    - At deploy time it applies `ref/` and `platform/`, then `tenant/` to every tenant schema in
      its placements, in parallel up to a set limit. It fails the rollout when any schema fails.
    - Between deploys it stays running in `watch` mode. It reads `platform.tenant.v1`, migrates the
      schemas of a new tenant, and publishes the result on `platform.tenant-migration.v1`.
    - The registry marks a tenant `active` only when every context has reported success.
    - A schema that fails is reported the same way, and the registry suspends that tenant. Nothing
      calls the registry directly.
  - **Expand, then contract.** Migrations run before the rollout while old code is still running,
    so a changelog only adds. A column or table is removed in a later release, after no code reads
    it. The guide's §10 rule already says this; tenancy makes it binding.

### 5.5 The tenant registry

A new platform service, `platform/tenant-registry`, delivered finished, like the flags and audit
services. Its own database. Internal network only. Its console and API sit behind the role
`platform-admin`.

The tenant record:

| Field | Meaning |
|---|---|
| `id` | the tenant slug, immutable |
| `name` | display name |
| `modes` | one or more of `realm`, `organization`, `api-client` |
| `identity` | the realm name, the organization id, or the API client ids |
| `hosts` | the subdomain and any custom domains (mode `realm`) |
| `placements` | per bounded context: database alias and schema |
| `status` | `provisioning`, `active`, `suspended`, `offboarding`, `removed` |
| `plan` | free text for now |
| `offboarding` | export required (default yes), grace period (default 90 days), retention of data after exit (default none), audit retention after exit (default `with-data`: the audit chain is exported and deleted with the tenant; or a period, during which it stays read-only for a platform auditor) |
| `limits` | the per-tenant rate limit (pools are per database, so there is no per-tenant connection share) |

It publishes every change as an event on `platform.tenant.v1` (compacted, P50 conventions). Services
and the gateway keep a copy as a read model.

**Readiness waits for that copy.** A service or gateway instance reports ready only after it has
read `platform.tenant.v1` up to the end at start-up. A cold start therefore never serves a request
without knowing its tenants. `TENANT_NOT_READY` covers only a tenant created after start-up that
has not arrived yet.

### 5.6 Lifecycle

**Provisioning.** One API call creates the record as `provisioning`. The registry then runs these
steps; each can be re-run, and records its progress:
1. Identity:
   - `realm` mode: create the realm with `apply-overlay.sh` and that tenant's values, plus a
     gateway client in that realm;
   - `organization` mode: create the organization;
   - `api-client` mode: create the client and hand over its credential once.
2. Database, in each bounded context's database: create the schema `t_<tenant>` and the roles
   `t_<tenant>__<context>_rw` and `_ro`, and grant `app_<service>` membership. The registry runs this with a
   provisioning role that owns tenant schemas; services never hold it.
3. Migrate: publish the tenant as `provisioning`. Each service's migrator migrates its schemas and
   reports on `platform.tenant-migration.v1` (§5.4). The registry waits until every context has
   reported.
4. Seed: create the tenant's default flags (P47: a property per tenant) and its first admin user in
   `realm` and `organization` modes.
5. Mark `active` and publish.

A failed step leaves the tenant `provisioning`, shown on the console with the error. Retry resumes
from that step.

**Suspension.** Set `suspended`. The gateway refuses the tenant within the read model's lag
(seconds). Data and identity stay.

**Offboarding.**
1. Set `offboarding`. The gateway refuses the tenant from then on.
2. If an export is required, the registry asks each service for the tenant's export. Each service
   exposes an export run mode that dumps its tenant schema, for example as `pg_dump` of
   `t_<tenant>` or CSV per table. The audit service exports the tenant's audit chain with its
   verification.
3. The export is handed over.
4. After the grace period, or at the end of retention if set:
   - drop the schemas and roles in every database;
   - delete the realm, organization or client;
   - delete the tenant's flags;
   - delete its audit streams, now under `with-data`, or when its audit retention ends;
   - mark `removed`, keeping the record with no data, as proof of removal.

### 5.7 What every existing piece gains

| Piece | Change |
|---|---|
| Kafka (P50) | Shared topics. The tenant goes in a header `tenant-id` and starts the message key (`<tenant>:<id>`). A consumer opens a tenant transaction from the header before it writes. A message without a tenant goes to the DLT. The outbox row stores the tenant. |
| Read models (P45) | Copies live in the consumer's tenant schema, because the copy is written in the tenant's transaction. |
| Audit (P46) | One hash chain per (tenant, service). The audit store keeps its monthly partitions. A tenant's removal deletes that tenant's streams whole, which breaks no other chain, and the deletion itself is recorded with the head hashes it removed. The console searches within one tenant at a time; the `auditor` role is per tenant, while a platform auditor role spans tenants for operations. |
| Activity | Records carry the tenant. |
| Idempotency (P44) | The key table is a tenant table, so the scope is tenant and subject. |
| Cache (P45) | Keys start with the tenant. |
| Flags (P41/P47) | A route flag can be switched for one tenant: an ff4j property per tenant overrides the global state. The console shows per-tenant switches. |
| Telemetry (P42/P43) | `tenantId` in every log line and span; metrics get a `tenant` tag only where cardinality allows (an allowlist, not every metric). |
| Gateway (P49) | Tenant resolution per route group, the status check, the per-tenant rate limit, stripping caller tenant headers, and the `X-Subject-Ref` rules. |
| Keycloak overlay (P48) | Runs per realm (`realm` mode) or once with organizations enabled (`organization` mode); `conformance.sh` per realm. |
| Templates | The slice template's repository and use case work unchanged inside a tenant transaction. A `ref` read example sits beside them. |

### 5.8 Skill changes

- Kit `core/tenancy/` on both stacks:
  - the tenant transaction (servlet: a `DataSource` decorator, or the transaction manager's
    connection preparation; reactive: the same on the R2DBC connection in the transaction);
  - the placement read model and the pool-per-database routing;
  - the `migrate` run mode across tenant schemas;
  - the `Caller` change;
  - the tenant route declaration and its start-up check;
  - Kafka header handling.
- New platform service: `platform/tenant-registry`, with its console, API, lifecycle steps, k8s
  manifests and README.
- Gateway: the three modes, tenant resolution, status, rate limit and header rules.
- Guide: a new §18 Tenancy. §6 (Caller, routes, modes, the second exception to "no machine
  identity"), §9 (tenant transactions, `ref` tables, schema rule change), §10 (split changelogs,
  migrate), §16 and §17 updated. `RULES.md` regenerated.
- `decisions.md`: P51 accepted with this spec.
- Opt-in: a system without tenants keeps today's behaviour. Tenancy is enabled per system
  (`elioo.tenancy.enabled`), and the sample harness gets a `--tenancy` modifier.
- Demos: two tenants on the shared database, one tenant on its own database, one `api-client`
  tenant. The smoke proves that each sees only its own rows, a suspended tenant gets 403, and an
  offboarded tenant's schemas are gone.

### 5.9 Tests that pin isolation

These tests belong to the kit:
- `tenantASeesOnlyItsRows`
- `queryOutsideTenantTransactionFails`
- `schemaQualifiedQueryToOtherTenantIsDenied`
- `pooledConnectionCarriesNoTenantToNextRequest`, run concurrently on both stacks, including a
  cancelled reactive chain
- `kafkaMessageWithoutTenantGoesToDlt`
- `consumerWritesIntoHeaderTenant`
- `idempotencyKeyDoesNotReplayAcrossTenants`
- `cacheKeyIsTenantScoped`
- `callerTenantHeaderIsIgnored`, at the gateway and the kit
- `refTableReadableNotWritable`
- `migrateReportsAndSuspendsAStuckSchema`

## 6. Failure modes

| Failure | What happens |
|---|---|
| The registry is down | Requests keep working from the read models; provisioning waits |
| A tenant's read model in a service lags a new tenant | That tenant's requests get 503 `TENANT_NOT_READY` until the copy has it (seconds); never a wrong schema |
| A migration fails for one tenant schema | migrate fails the rollout; that tenant is suspended; the others are unaffected |
| A tenant's own database is down | That tenant gets 503 `DATABASE_ERROR`; the others are unaffected, because it has its own pool |
| A kit bug skips the tenant transaction | The query fails on `no_tenant` (fail closed) |
| An offboarding step fails | The tenant stays `offboarding`, refused at the gateway; the console shows the step; retry resumes |

## 6a. Scale notes

- **Keycloak realms.** Hundreds of realms work, but each one costs Keycloak start-up time and
  memory. The build measures start-up, memory and provisioning time at 100 and 300 realms and
  writes the ceiling into the guide. A system expecting more tenants than that ceiling uses
  `organization` mode for its smaller tenants.
- **Migrate time** grows with the number of tenant schemas. The build measures a run across 300
  schemas and sets the default parallelism from it.

## 7. Left to the builder

- The exact Spring hook for the tenant transaction on each stack.
- The migrate parallelism limit and its run report format.
- The export format per service.
- The registry console's layout.
- The order of provisioning steps where they are independent.
- Moving a tenant from shared to its own database is a runbook, not code: suspend, dump, restore,
  update the placement, resume.

## 8. My calls (for Tanvir to check)

1. **`SET LOCAL search_path` plus `SET LOCAL ROLE` per transaction**, one pool per database, and
   fail closed through a `no_tenant` default schema.
2. **Every read runs in a read-only transaction** too, so that it gets the tenant.
3. **Tenant entities name no schema; `ref` entities keep `@Table(schema = "ref")`.** This changes
   today's rule, and ArchUnit enforces it.
4. **The "API key" is an OAuth client per customer**, not a static key. Opaque doctors arrive as
   `X-Subject-Ref`, accepted only on `api-client` routes from a client token.
5. **A tenant registry service** owns the lifecycle and publishes `platform.tenant.v1`. Services and
   the gateway read it as a read model.
6. **Shared Kafka topics, with the tenant in a header and in the key**, not a topic per tenant.
7. **Audit chains per (tenant, service)**, with tenant partitions so a removal breaks no chain.
8. **Per-tenant flag overrides** through ff4j properties.
9. **Tenancy is opt-in per system**, so a system without tenants is unchanged.
10. **The registry runs provisioning with its own schema-owning role**; services never create
    schemas.
11. **The tenant slug is immutable** and is the schema name's root.
12. **A route group whose mode is not one of the tenant's modes is refused at the gateway** (403
    `TENANT_MODE_MISMATCH`).
13. **The tenant is a Keycloak claim, `tenant_id`.** The gateway relays tokens unchanged, and
    services verify them locally as today.
14. **`X-Subject-Ref` is trusted only together with an `api-client` client token**, the same
    pattern as `trust-gateway` headers.
15. **Tenant roles are granted `WITH INHERIT FALSE`** (Postgres 16+), and named per context
    because roles are cluster-wide. This protects against query bugs, not against SQL injection.
16. **Infrastructure tables (outbox, idempotency, inbox, quarantine) live in one `platform` schema
    per database**, with `tenant_id`, row-level security and the same transaction. Relays poll one
    table per database, not hundreds of schemas.
17. **A per-service migrator holds the DDL credential.** It migrates every tenant at deploy time,
    watches for new tenants between deploys, and reports results on
    `platform.tenant-migration.v1`. Migrations are expand-then-contract.
18. **Readiness waits for the tenant read model.**
19. **In `organization` mode, one login can act for several tenants, one at a time.** Each tenant's
    data about that person is separate, keyed by `(tenant, subject)`. That is the case Tanvir
    described for this mode. "One person, one tenant" holds in the other two modes.
20. **Realm count is measured in the build**, and the ceiling written into the guide.
