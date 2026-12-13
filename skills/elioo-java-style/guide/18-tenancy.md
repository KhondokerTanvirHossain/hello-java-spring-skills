## 18. Tenancy

One system can serve many tenants (hospitals, clinics, customers), each in its own schema, with the
database itself keeping one tenant's rows out of another's reach. The tenant is a claim in the
caller's token; the kit opens every transaction in that tenant's schema and role; a service never
names a tenant in a query. (accepted: P51)

Tenancy is opt-in, per system. A service without it carries none of it and behaves exactly as before:
`elioo.tenancy.enabled` is `false` in the kit. A service that serves tenants copies the tenancy layer
(`kit/common/tenancy/`, `kit/<stack>/tenancy/`, which needs the messaging layer, §16) as
`kit/README.md` says, and its `tenancy.properties` sets `elioo.tenancy.enabled=true`.
`scripts/build-sample.sh --tenancy` renders the sample that way, and `tests/sample/tenancy/apply.sh`
shows the edits a slice makes to its own files (A slice under tenancy, below).

### When to use it

- **Use it** when one deployment serves several organisations whose data must never meet, and a
  tenant may later need a database of its own, an export of its data, or removal.
- **Do not use it** for one organisation with departments: that is roles and owners (§6, §9).
- **Identity only** (`elioo.tenancy.isolation=rls`): a service that must know the caller's tenant
  but keeps one schema and isolates rows itself (Identity-only tenancy, below).

### The tenant in a request

The tenant comes from the verified token and nowhere else (§6):

- The claims are `tenant_id` (a slug, `[a-z][a-z0-9-]{1,30}`, immutable once issued) and
  `tenant_mode` (`realm`, `organization` or `api-client`). With tenancy on, `TenantClaimsConverter`
  turns a verified token into a `TenantJwtAuthenticationToken` carrying both; a `tenant_id` that is
  no slug is no tenant (never an exception), and a tenant route then refuses the request.
- `Caller` is `Caller(String userId, Set<String> roles, String tenantId)`: `tenantId` is `null` without
  tenancy, or for a caller whose token names none.
- A header, a path, a query, a body or `baggage` never sets the tenant (`callerTenantHeaderIsIgnored`).
- **Tenant routes and platform routes** (R4). `elioo.tenancy.tenant-routes` (default `/api/**`) and
  `elioo.tenancy.platform-routes` (default none) are path patterns matched against the service's
  route patterns. A tenant route needs a caller with a tenant; a platform route never binds one, even
  for a caller that has one. `RouteRoleCheck` refuses the start when an `/api` route is in neither
  list or in both, when a `public` route is a tenant route (no token, so no tenant), or when a
  platform pattern matches no route, naming each (`RouteTenancyCheckIntegrationTest`).
- **Service tokens carry no tenant** (R5). A token holding `elioo.security.service-role` (P42) is 401
  `AUTH_REQUIRED` on a tenant route, with a tenant claim or without one, and whatever tenant it names is
  never logged or sent on. Services call each other's tenant routes with the user's own token relayed;
  a service token reaches platform routes only.

**Admission.** On a tenant route the stack's `TenantAdmissionFilter`, right after the caller is
recorded, asks `TenantAdmission`; admitted, it binds `TenantContext` for the rest of the request and
unbinds it as the request ends. The first refusal that applies wins:

| The caller | Answer |
|---|---|
| a service token, or no tenant | 401 `AUTH_REQUIRED` |
| any tenant, before the directory has been read to the end once | 503 `TENANT_NOT_READY`, `Retry-After: 5` |
| a tenant the directory does not hold | 503 `TENANT_NOT_READY`, `Retry-After: 5` (R3) |
| `removed` | 401 `AUTH_REQUIRED` |
| `suspended` or `offboarding` | 403 `TENANT_SUSPENDED` |
| `provisioning` | 503 `TENANT_NOT_READY` |
| a `tenant_mode` the tenant's `modes` do not hold | 403 `TENANT_MODE_MISMATCH` |
| a token from a realm under `issuer-base` that is not the tenant's own, in any mode | 401 `AUTH_REQUIRED` |
| mode `realm` from the shared issuer, or from an issuer that is not the tenant's own realm | 401 `AUTH_REQUIRED` |
| no placement for this service's context (`isolation=schema`) | 503 `TENANT_NOT_READY` |

A service cannot tell an unknown tenant from one it has not read yet; the gateway has already refused
the unknown one with 401, so here it is 503 and the client retries. Before the directory has caught up
(Readiness, below) a record it holds may be one whose `suspended` or `removed` record is still to come,
so every tenant is 503 until then (`TenantDirectoryCatchUpIntegrationTest`).

### Access modes, the service's side

The gateway resolves the tenant per route group (`platform/gateway/README.md`); the service sees a
token and checks it as above, whatever the mode:

- **`realm`**: each tenant has a realm of its own. Set `elioo.tenancy.issuer-base` to where tenant
  realms issue tokens, ending in `/realms/` (start-up refuses any other ending); a tenant's issuer is that plus its record's
  `identity.realm`. The service then verifies each token against the keys of its own issuer: the
  shared one (`spring.security.oauth2.resourceserver.jwt.issuer-uri`) or a realm the directory holds
  (`TenantIssuers`, the stack's `TenantIssuerResolver`). A realm no record names yet is 503
  `TENANT_NOT_READY`, without any key fetch, and so is every realm under `issuer-base` until the
  directory has caught up; any other issuer is 401. On that path the kit builds
  every issuer's decoder itself, and picks where its keys come from. The shared issuer's come from
  Boot's `jwk-set-uri` when it is set. A realm's come from `elioo.tenancy.internal-issuer-base` when
  it is set: the address where the realms are reached inside the cluster, ending in `/realms/` like
  `issuer-base` (start-up refuses any other ending), so a realm's keys are read from that plus
  `<realm>/protocol/openid-connect/certs`. Otherwise the keys are found from the issuer itself.
  Whatever the source, the token's `iss` is checked against the public issuer (`issuer-base` plus
  the realm, or `issuer-uri`), and the audience as without realms. A decoder that reads a key-set
  URL accepts the algorithms Boot's `jws-algorithms` lists (RS256 when unset, Keycloak's default);
  one that finds its keys from the issuer accepts those its key set names. Without `issuer-base` the
  service verifies the one `issuer-uri` only, and a realm tenant's token is refused 401
  (`RealmIssuerIntegrationTest`).
- **`organization`**: tenants share one realm; the active organisation is mapped to `tenant_id`.
- **`api-client`**: a tenant's own system calls with a client-credentials token whose `tenant_id`
  is set on its client. It may name the person it acts for in `X-Subject-Ref`
  (`[A-Za-z0-9._-]{1,128}`): the caller's `userId` becomes `ref:<value>`, roles and tenant stay the
  token's. A malformed header is 400 `FIELD_INVALID` ("Invalid header: X-Subject-Ref"); no header
  means the caller is the client itself. From any other token the header is ignored with one WARN.
  A valid value is the caller's subject, so `userId=ref:<value>` is on every log line and in the
  baggage (P30: logged as it is, not hashed); the client sends an opaque id, never a name or an
  email. A malformed or ignored value is never logged (`SubjectRefIntegrationTest`).

### Placement and pools

A tenant has, per context (`elioo.tenancy.context`, default `{{schema}}`, `^[a-z][a-z0-9_]{0,24}$`), a
**placement**: a database alias and its schema `t_<slug>` (each `-` an `_`). Placements live in the
tenant registry and reach every service through the in-memory `TenantDirectory` (R2), never a call
during a request.

**The databases.** Each alias names one database and one pool, named `elioo-db-<alias>`:

```properties
elioo.tenancy.platform-database=${TENANCY_PLATFORM_DATABASE:shared-1}
elioo.tenancy.databases.shared-1.jdbc-url=${DB_JDBC_URL}
elioo.tenancy.databases.shared-1.r2dbc-url=${DB_R2DBC_URL:}
elioo.tenancy.databases.shared-1.username=${DB_USERNAME}
elioo.tenancy.databases.shared-1.password=${DB_PASSWORD}
elioo.tenancy.databases.shared-1.max-pool-size=${DB_POOL_MAX_SIZE:20}
```

- `elioo.tenancy.platform-database` names the alias that holds the `platform` tables and serves
  work with no tenant. `shared-1` is the service's own database, as without tenancy, with its defaults
  from the `DB_*` variables.
- A database of a tenant's own is one more alias: `elioo.tenancy.databases.<alias>.jdbc-url`,
  `.r2dbc-url`, `.username`, `.password` and `.max-pool-size`. The JDBC URL serves the migrator on
  both stacks; the R2DBC URL only the reactive pool. Each alias states its own size (P36):
  `max-pool-size` sizes that pool alone; `spring.datasource.hikari.maximum-pool-size` and
  `spring.r2dbc.pool.max-size` size none of them, and only `shared-1`'s default reads
  `DB_POOL_MAX_SIZE`. `max-pool-size` is required: an alias without it refuses to start, so no pool
  is left at a library default (the `PoolSettingsCheck` rule, §9). The other pool settings come from
  the service's `spring.datasource.hikari.*` or `spring.r2dbc.pool.*`, the same for every pool. Each
  pool has its meters: `hikaricp.*` tagged `pool=elioo-db-<alias>` (servlet), `r2dbc.pool.*` tagged
  `name=elioo-db-<alias>` (reactive) (`everyDatabasePoolHasMeters`).
- The migrator logs in as itself: `MIGRATOR_DB_USERNAME` and `MIGRATOR_DB_PASSWORD`
  (`elioo.migrate.username`, `.password`), on each alias's JDBC URL.
- The service's code sees one routing `DataSource` (servlet) or `ConnectionFactory` (reactive). A
  connection comes from the current tenant's placement; with no tenant, from the platform database. A
  tenant placed on an alias the service does not hold is 503 `TENANT_NOT_READY`. A tenant whose own
  database is down answers 500 `DATABASE_ERROR`, and the others are untouched
  (`TenantPoolsIntegrationTest`).

**Bootstrap.** A DBA runs `kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql` once per
database, as a superuser, before the first deploy (it is idempotent), and then the tenant registry's
`platform/tenant-registry/docker/context-db-bootstrap.sql`, which adds `tenant_provisioner`, the role
that provisions tenant schemas. It holds no password either: the DBA passes the registry's Secret as
`-v PROVISIONER_PASSWORD=…`, and a run without it stops. The kit's script creates the logins `app_<service>` (the service) and
`migrator_<service>` (the migrator), the roles `tenant_owner` (owns every tenant schema; granted to the
migrator), `ref_writer`, `ref_reader` and `tenant_platform`, the schemas `no_tenant`, `ref` and
`platform`, and sets `app_<service>`'s `search_path` to `no_tenant` in that database. Passwords are
set out of band. The two logins keep the service's name as it is, so a service whose name holds a `-`
(`health-record`) has the login `app_health-record`: every SQL statement that names one quotes it
(`ALTER ROLE "app_health-record" PASSWORD ...`), as the kit's scripts and changelogs and the registry's
`DatabaseProvisioner` do, while a JDBC user name and a `rolname = '...'` comparison take it unquoted.

**Provisioning a tenant** (the registry does it; `kit/common/tenancy/src/test/resources/tenancy/provision-tenant.sql`
is the reference) creates `t_<slug>` owned by `tenant_owner`, the roles `t_<slug>__<context>_rw` and
`_ro` (NOLOGIN), default privileges so a table the migrator creates later needs no grant, makes both
roles members of `ref_reader` and `tenant_platform`, and grants them to the app login set-only:

```sql
GRANT t_alpha__meds_rw, t_alpha__meds_ro TO "app_meds" WITH INHERIT FALSE, SET TRUE;
```

Postgres 17 is the floor (`postgres:17-alpine`, Testcontainers included).

### The tenant transaction

The stack's transaction manager (`TenantJdbcTransactionManager`, `TenantR2dbcTransactionManager`, R1)
runs, as the first statements of every transaction that has a tenant, read or write:

```sql
SET LOCAL search_path TO t_alpha, ref; SET LOCAL ROLE t_alpha__meds_rw; SET LOCAL app.tenant = 'alpha';
```

`_ro` replaces `_rw` in a read-only transaction. All three end with the transaction, so a pooled
connection goes back as it came (`pooledConnectionCarriesNoTenantToNextRequest`). The names are built
through `TenantNames` from a checked slug and context, so nothing else reaches the SQL.

- **Reads are transactional too.** Only a transaction sets the schema and the role, so every public
  method of an application service is `@Transactional`, `readOnly = true` for a read (R12,
  `tenant_use_cases_are_transactional`). That holds even for a method with no persistence port, a pure
  computation: the rule cannot tell which use case reaches the database, and one that later does must
  not run in `no_tenant`. The plain templates keep today's text; a tenancy slice adds the annotations.
  The one exception is a `Republisher`'s `topic()` and `republishAll()` (§16): the second opens a
  transaction per page itself, in the tenant the runner binds, and the first reads nothing; neither
  carries `@Transactional`, and the republisher stays in `application/service` on both stacks.
- **Read-only twice.** An insert in a read-only tenant transaction is refused by the driver's read-only
  transaction first (SQLSTATE 25006), on both stacks; the `_ro` role is the second layer (42501).
- **One tenant per transaction.** A transactional entry, a join or a new transaction, that sees a
  different tenant from the one the transaction began for (or a tenant where there was none, or none
  where there was one) is refused with `IllegalTransactionStateException`
  (`tenantChangeInsideTransactionIsRefused`).
- `TenantContext` is the one source of the current tenant: admission binds it on a request, the Kafka
  interceptor on a record, `TenantContext.open(slug)` in a job (servlet: a thread-local; reactive: the
  Reactor context, then a thread-local). `CallerContextFilter` only logs it.

### Fail closed

The pool's login is `app_<service>`. Its `search_path` is `no_tenant`, an empty schema granted to
nobody, and it holds the tenant roles `WITH INHERIT FALSE`: it can `SET ROLE` to them and has no
privilege of its own.

- A query outside a tenant transaction finds no tenant table: 42P01
  (`queryOutsideTenantTransactionFails`). A kit bug that skips the tenant transaction fails, never
  reads.
- A hand-written query that names another tenant's schema fails on permissions: 42501
  (`schemaQualifiedQueryToOtherTenantIsDenied`).
- **What it protects against:** query bugs, and a wrong or forgotten tenant. **What it does not:** SQL
  injection, which could run `SET ROLE` itself. Injection stays prevented by parameterized queries
  (§9): every value is bound, never concatenated.

### `ref` and `platform`

**`ref`** holds reference data every tenant reads (a code list, a drug catalogue), one schema per
database. Every tenant role reads it through `ref_reader`; only `ref_writer`, the role of import jobs,
writes it (`refTableReadableNotWritable`). A `ref` entity keeps `@Table(schema = "ref", name = …)`,
is never a `BaseEntity`, and is read through a plain Spring Data `Repository`, never a
`GenericRepository` (`ref_entities_are_read_only`). A service may read `ref` and write a tenant's
tables in one transaction. The read example is in `templates/{common,<stack>}/tenancy/`
(`templates/README.md`, Tenancy).

**`platform`** holds the kit's own tables, one set per database: `platform.outbox_event` and
`platform.idempotency_key` (R9). Each carries `tenant_id text NOT NULL DEFAULT
current_setting('app.tenant') CHECK (tenant_id <> '')`: writers never name it, and outside a tenant
transaction the default raises. Row-level security has two policies: `tenant_rows TO tenant_platform`
(a tenant's own rows only, `USING` and `WITH CHECK`) and `service_jobs TO app_<service>` for the relay
and the cleanup jobs, which run once per database alias with no tenant. Tenant roles may `INSERT` on the
outbox and `SELECT, INSERT, UPDATE` on idempotency keys; the app login may `SELECT, UPDATE, DELETE` on
both (the purge's `FOR UPDATE SKIP LOCKED` needs `UPDATE`) (`PlatformRlsIntegrationTest`).

### A slice under tenancy

A tenancy service's slice differs from the plain templates in four places, which
`tests/sample/tenancy/apply.sh` applies to the sample and a team applies by hand:

1. **Entities name no schema**: `@Table(name = "vital_sign")`, found through the tenant transaction's
   `search_path` (`tenant_entities_name_no_schema`); hand-written SQL names none either
   (`FROM vital_sign`). `ref` entities keep `schema = "ref"`.
2. **Every public application-service method is `@Transactional`**, `readOnly = true` for a read:
   the slice's service, its `Apply…ChangeService`, and any other service in `application/service`.
3. **The changesets move** to `db/changelog/tenant/`, without the schema prefix, included in
   `db/changelog/tenant/db.changelog-tenant.yaml` in dependency order; the layer removes the master
   changelog (`REMOVES`).
4. **Integration tests** seed and read through `testData`, the tests' own connection, which works in
   alpha's schema (`TestTenancy`), naming no schema (the kit's tables are `platform.`); a test that
   calls a port or a repository directly wraps it with `inDefaultTenant(bean, Type.class)`, so each
   call runs in alpha's tenant transaction.

### Migrations and the migrator

Liquibase never runs at start-up under tenancy: `tenancy.properties` sets
`spring.liquibase.enabled=false` and `TenancyStartupCheck` refuses `true` (R6). The changelogs are split
(§10): `db/changelog/tenant/` (every tenant schema, as `tenant_owner`), `ref/` and `platform/` (once per
database, as the migrator).

**The migrator is the service's own image in a run mode** (`MigrateRunner`, single replica):

```
java -jar app.jar --elioo.migrate=deploy     # apply the changelogs and exit
java -jar app.jar --elioo.migrate=watch      # the same, then stay up for new tenants
```

A migrate run (and an export run) sets seven properties above everything the service sets
(`MigrateModeEnvironment`): `spring.main.web-application-type=none`, `spring.liquibase.enabled=false`,
`elioo.messaging.enabled=false`, `spring.kafka.listener.auto-startup=false`,
`elioo.flags.enabled=false`, `elioo.audit.enabled=false` and `spring.main.lazy-initialization=true`.
`@NotMigrating` keeps a scheduled job, a lifecycle or a runner out of such a run: on the class of a
scanned `@Component`, or on the `@Bean` method (or configuration class) of a bean a method makes,
never on that bean's class. The kit's own carry it, a service puts it on its own.

**Deploy** (`TenantMigrationPlan`, `TenantSchemaMigrator`, which takes the `Clock`):
1. waits for the tenant directory to catch up, at most `elioo.migrate.directory-timeout` (60 s); past
   it the run exits 1 before any database is touched;
2. applies `ref/` and `platform/` to every database alias, then each `MigrationStep`'s
   `afterDatabase`;
3. applies `tenant/` to the schema of every tenant the directory places in this context and has not
   removed, `elioo.migrate.parallelism` at once (default 16), then each step's `afterTenantSchema`, and
   publishes each schema's result on `platform.tenant-migration.v1` (key `<slug>:<service>`, header
   `tenant-id`). The registry marks a tenant `active` only when every context reported success, and
   suspends it on a failure.

The report (R7), one INFO line per database and per tenant schema, then the summary:

```
Migrated: database=shared-1, status=succeeded, changesets=2, ms=412
Migrated: tenant=alpha, context=meds, database=shared-1, status=succeeded, changesets=3, ms=188
Migrated: tenant=beta, context=meds, database=shared-1, status=failed, changesets=0, ms=5003, error=LockException
Migrate deploy: schemas=2, succeeded=1, failed=1, ms=5410
```

`error` is the exception's simple class name, never its message (D17). Exit **0** when nothing failed;
**1** when a schema, a database or a report failed, or the directory did not catch up; **2** on a usage
error (`watch` without tenancy, an unknown value). One failed schema fails the run, and every other
schema still migrates.

**Watch** migrates a tenant when its record arrives as `provisioning`, or when its placement for this
context differs from the last one this process saw (R8); a `removed` tenant is never touched. Watch has
no web server, so after a successful deploy phase it touches `elioo.migrate.ready-file` (default
`/tmp/elioo-migrate.ready`) and removes it as it ends: compose and Kubernetes probe it with `test -f`.
As the context closes, watch starts no new migration and waits up to 35 s for the running ones and
their reports: set the migrator's `terminationGracePeriodSeconds` to 40 or more. A report that failed
is tried again every 10 s until it lands.

**`MigrationStep`** (R19) is work a service does on the database after its changelogs, as the
migrator, with no `SET ROLE` (a CDC publication's upkeep is one). Every step bean runs in `@Order`
order: `afterDatabase(con, alias)` after each database (`main` without tenancy), and
`afterTenantSchema(con, tenantId, schema)` after each tenant schema, in deploy and watch, before that
schema's result is reported. `afterTenantSchema` runs **concurrently**, for up to
`elioo.migrate.parallelism` schemas, each on its own migrator connection: a step that touches an
object shared between schemas (one publication, one sequence, one `platform` table) serialises itself,
with an advisory lock or the object's own lock. A step that throws fails its schema (or, in
`afterDatabase`, the run). A step runs on every deploy, so it is safe to run again.

**Parallelism.** Measured on 300 schemas (`./gradlew migrateScale`, servlet; both stacks carry the test and migrate
with the same JDBC code): 1 → 25.4 s, 4 → 12.8 s,
8 → 9.6 s, 16 → 7.4 s. 16 is the fastest measured (1, 4, 8, 16); higher values were not measured. The migrator opens one connection
per running schema; the database must allow that many beside the services.

**Expand, then contract** is binding: every schema migrates before the rollout, while the old code
still runs, so a `tenant/` changeset only adds. A column or table goes in a later release, once no
running code reads it.

### Identity-only tenancy

`elioo.tenancy.isolation=rls` (R20) keeps the identity half: the directory, readiness, admission,
`Caller.tenantId`, realm issuers and the Kafka header. It drops the data half: placements and the
placement check in admission, the pools per database, the tenant transaction manager, the migrator
across tenant schemas, and the `platform`/outbox checks of `TenancyStartupCheck`. The service keeps its
one schema and pool and isolates rows itself with row-level security, setting `SET LOCAL app.tenant`
in its own transactions.

- **Where it is set.** In the service's own copy of `tenancy.properties`:
  `elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:rls}`. A line in `application.properties` does
  nothing: the imported file outranks it (the environment variable outranks both).
- **The lay-down** (`kit/README.md`; `scripts/build-sample.sh --tenancy-rls`): copy the layer, make the
  same two edits, apply neither `REMOVES` nor `REPLACES`, and delete every `# --- isolation=schema only`
  block of the copied `.properties` files.
- **Start-up refuses** `rls` together with `elioo.tenancy.platform-database`, or with
  `elioo.messaging.outbox-table` or `elioo.idempotency.table` naming a `platform.` table.
- **Migrate.** `--elioo.migrate=deploy` applies the master changelog as the migrator's login
  (`SingleSchemaMigrationPlan`), on a database the migrator owns: on a database prepared with the
  tenancy `bootstrap.sql` it exits 1. `watch` exits 2: there is nothing to watch.
- **Republish** runs once per tenant that is not `removed`, each bound in turn.
- `--elioo.export` exits 2: there are no placements to export.

### Export

A tenant's data leaves a service as a zip (R21), for offboarding or a request for one's data:

```
java -jar app.jar --elioo.export=alpha [--elioo.export.out=file:/exports]
```

- The run (`ExportRunner`, a migrate-like run with the same seven properties) waits for the
  directory, then exports, as the migrator acting as `tenant_owner`, in one read-only
  repeatable-read transaction, every table of `t_<slug>` except Liquibase's two, each as
  `<table>.csv`, plus `manifest.json` (`tenantId`, `service`, `context`, `commandId`, `createdAt`,
  and per file `name`, `rows`, `sha256`) (`TenantExporter`). `ref` and `platform` rows are never
  exported.
- The object is `<slug>/<commandId>/<service>-<context>.zip`, written to `--elioo.export.out`, else
  `elioo.export.destination` (`ELIOO_EXPORT_DESTINATION`): `file:/dir` or `s3://bucket/prefix`
  (endpoint `elioo.export.s3-endpoint`, region `elioo.export.s3-region`, credentials from the AWS
  default chain, never a setting). An existing object is never overwritten.
- Exit **0** exported (one INFO line `Exported: tenant=…, context=…, commandId=…, location=…,
  bytes=…, ms=…`); **1** the export failed, the tenant has no placement here, or the directory did not
  catch up; **2** a usage error: no slug, no or a malformed destination, no tenancy layer
  (`ExportRefusal` in the base kit) or `isolation=rls`.
- **In watch**, `TenantCommandListener` answers `kind:"export"` commands on
  `platform.tenant-command.v1` (group `<service>-tenant-commands`) with one result each on
  `platform.tenant-command-result.v1`; any other kind (`remove-audit` included) is ignored. Dropping a
  tenant's schemas and roles is the registry's, never a service's.

### Kafka

With tenancy, events carry the tenant (§16):

- Every record has the header `tenant-id` and the key `<slug>:<id>` (`EventKey`); a consumer reads the
  id with `EventKey.parse(record.key()).id()`, with tenancy or without.
- `TenantRecordInterceptor`, registered on every listener container factory before a service's own
  interceptor, binds the header's tenant on the container's thread for the record, so the use case's
  transaction is that tenant's (`consumerWritesIntoHeaderTenant`). A record without `tenant-id`, or
  with one that is no slug, goes to the dead-letter topic at its first attempt
  (`MissingTenantException`, `kafkaMessageWithoutTenantGoesToDlt`), as does one for a tenant the
  directory holds as `removed` (`RemovedTenantException`, `removedTenantRecordGoesToDlt`): retried, it
  would stall the partition for every tenant; and so does one whose key is `<slug>:<uuid>` with another
  slug than its header (`TenantKeyMismatchException`, `headerAndKeyTenantMismatchGoesToDlt`; a key of
  another form, such as the audit trail's, is not compared). A record for a tenant the directory does not hold yet is
  `TENANT_NOT_READY`, a transient failure: the partition pauses and retries until the directory has it, with
  `isolation=rls` as with `schema` (`unknownTenantHeaderRetriesUntilTheDirectoryHasIt`,
  `RlsIsolationIntegrationTest.unknownTenantRecordWaitsUntilTheDirectoryHoldsIt`). So is every record of a service
  topic until the directory has caught up: the listeners start with the service, before the directory is read to
  the end, and a tenant held as `active` by then may be one whose `removed` record is still to come; once caught up,
  a removed one goes to the dead-letter topic (`recordsWaitUntilTheDirectoryHasCaughtUp`). The listener never runs
  for a record the interceptor refuses. A record of
  a platform topic (`platform.*`, `TenantRecordInterceptor.PLATFORM_TOPIC_PREFIX`) passes unchanged with no tenant
  bound: it is about a tenant, not data in one, so analytics' `TenantRemovedListener` gets a removed tenant's record.
- **The interceptor is on the factories only.** A container built by hand, and a batch listener, get
  no tenant bound and no dead letter for a missing one: under tenancy every listener is a
  `@KafkaListener` on a kit factory, one record at a time.
- The relay runs once per database alias, each with its own lock and meters tagged
  `database=<alias>` (§16); republish runs once per tenant placed in this context.
- **The service's `KafkaUser`** (`platform/kafka/strimzi/users/`) needs, beside its own topics: Read on
  `platform.tenant.v1` (the directory reads it with no group, every partition from the start), Read on
  `platform.tenant-command.v1` with the group `<service>-tenant-commands`, and Write on
  `platform.tenant-migration.v1` and `platform.tenant-command-result.v1` (the migrator's).

### Cache, idempotency, flags and audit

- **Cache** (§9): a `CachedLookup` entry belongs to the tenant that loaded it; another tenant, or a
  call with no tenant, never gets it (`cacheKeyIsTenantScoped`). With no tenant bound (a platform
  route, an MVC async dispatch) the tenant is the caller's, from the verified token, since the loader
  usually relays that caller's token (`noTenantContextScopesByTheCallersTenant`). Only a call with
  neither shares one key, as without tenancy.
- **Idempotency** (§6, §9): a key's scope is `<tenantId>/<userId>` for a caller with a tenant
  (`ref:<id>` included), so a key never replays across tenants, whatever the isolation
  (`sameUserAndKeyInTwoTenantsAreTwoRequests`). With `isolation=schema` the keys live in
  `platform.idempotency_key`, keyed `(tenant_id, scope, idem_key)` and under row-level security
  (`idempotencyKeyDoesNotReplayAcrossTenants`); with `rls` they stay in the service's own table. The
  purge runs once per database. **Idempotency keys are for tenant routes**: with `isolation=schema` a
  platform route has no tenant transaction, so its claim runs as the app login, which may not insert
  a key, with no `app.tenant` to fill the key's tenant, and the request fails.
- **Flags** (§15, R11): the ff4j property `tenant.<slug>.<feature>` overrides one feature's on/off for
  that tenant's callers, and only for a feature the snapshot holds: `false` is off; `true` evaluates it
  as an enabled feature, so its permissions and strategy still narrow it, and an expression strategy
  reads every other feature at its global state, not at the tenant's override of it. The flags server
  writes the properties.
- **Audit** (§17): the event carries `tenantId`, the record the `tenant-id` header and the key
  `<slug>:<entityType>:<id>`; the audit service chains each tenant's events apart.

### Readiness

`TenantDirectory` is rebuilt at every start from `platform.tenant.v1` (each record carries the tenant's
`id`, `name` (required), status, modes, identity and placements; the contract), read from the beginning by a
group-less consumer on its own thread; for one tenant the record with the newest `updatedAt` wins, and
a null or unreadable value is ignored with one WARN. The readiness indicator `tenantRegistry` keeps the
instance `OUT_OF_SERVICE` until the topic has been read to the end once
(`management.endpoint.health.group.readiness.include=readinessState,tenantRegistry`), with the number
of tenants as its detail. Readiness only keeps traffic away; the directory guards itself too. Until it
has caught up, admission answers every tenant 503 `TENANT_NOT_READY`, no realm under `issuer-base` is
trusted, the Kafka interceptor retries every record of a service topic in place, and the routing
`ConnectionFactory`/`DataSource` refuses a tenant's connection with `TENANT_NOT_READY` (for work that binds a
tenant itself, such as a job); migrate, export and republish runs wait for it
(`TenantDirectoryCatchUpIntegrationTest`). Tests and local runs read the same records from JSON instead:
`elioo.tenancy.directory.source=file` and `elioo.tenancy.directory.file`.

### Telemetry

- Log field `tenantId` (`MDCKeys.TENANT_ID`) on every line of a request with a tenant; span attribute
  `tenant.id` on the server span.
- W3C baggage `tenantId` beside `userId`, for logging only: a caller's own `tenantId` baggage is never
  extracted, and the token's tenant is the one sent on.
- Metric tag `tenant` (the slug, or `none`) only on the meters `elioo.tenancy.tenant-tagged-metrics`
  lists (default `http.server.requests`), and only for a tenant the directory holds
  (`TenantObservationFilter`): a tag on every meter would multiply every series by the number of
  tenants.

### The tenant registry

`platform/tenant-registry/` is a finished platform service, the one that makes a tenant real and
removes it again. It is internal (a NetworkPolicy and an internal ingress, never the public gateway),
every call and console page needs the realm role `platform-admin`, and it has a database of its own.

- **The record** is the contract's JSON: `id`, `name`, `modes`, `identity`, `hosts`, `placements`,
  `status`, `plan`, `offboarding` and `limits`. Every change is written through the outbox to
  `platform.tenant.v1` (compacted, key = slug), where the gateway, the audit service, the flags server
  and every migrator read it. A removed tenant's record stays on the topic as proof; it is never
  tombstoned.
- **Provisioning** is six recorded steps: `identity`, `database`, `migrate`, `seed-flags`,
  `seed-admin`, `activate`. A step that fails waits; `retry` runs again from the failed step. The
  tenant is first published (as `provisioning`) at `migrate`, after `database` has made its schemas,
  and the step waits for every service's report on `platform.tenant-migration.v1`. **Suspension** is
  a status change that needs a reason (kept in the history) and is published as `suspended`; the
  tenant's requests are refused with 403 `TENANT_SUSPENDED`, while its data and identity stay. A
  `platform-admin` suspends and resumes; a failed migration report also suspends an `active`
  tenant, and nothing resumes it automatically. A placement move requires it.
- **Offboarding** is nine steps. `export` sends one command on `platform.tenant-command.v1`, which
  every service holding the tenant answers on `platform.tenant-command-result.v1` (Export, above);
  `handover` waits for a `platform-admin` to confirm the files were handed over; `grace` waits
  `max(graceDays, dataRetentionDays)` days from the start; then the schemas and roles are dropped and
  the identity and the tenant's flag overrides deleted. With audit retention `with-data` the audit
  streams go next, before the tenant is marked `removed`; with a retention period (§17) they go after
  it, once the period, counted from `removedAt`, has run. The audit service removes them through its
  removal function, which writes a `TENANT_STREAMS_REMOVED` row in its `console` stream, and verify then
  names each stream as removed by that command (§17). An export that keeps failing can be skipped
  by a `platform-admin` with a reason, which the history keeps; the tenant then leaves without that
  copy.
- **The database boundary.** `tenant_provisioner` runs the statements of `provision-tenant.sql`; no
  service ever holds it. It is made by the registry's `context-db-bootstrap.sql`, run in each context
  database after `bootstrap.sql` (Moving a tenant to its own database, below).
- **Identity** goes through the Keycloak overlay (§6): a realm `t-<slug>` for `realm` mode, an
  organization with alias = slug for `organization`, a client `api-<slug>` for `api-client`. An API
  client's secret and the first admin's temporary password are returned once and stored nowhere.

The API, the console, the configuration and the step details are in
`platform/tenant-registry/README.md`; going live is `platform/tenant-registry/GO-LIVE.md`.

### How many realms

A tenant in `realm` mode costs Keycloak a realm, so the count is measured, not guessed.
`scripts/measure-keycloak-realms.sh` starts Keycloak 26.8.2 in production mode with a 2 GiB container
limit and measures 100 and 300 realms; the table is the run of 2026-12-09 on a machine of 10 CPUs with
7.7 GiB for Docker. Start-up is the median of three restarts, provisioning is five real overlay runs
(`--create-realm`) for fresh tenants.

| realms | start-up | memory | heap | provisioning median | provisioning max |
|---|---|---|---|---|---|
| 100 | 5.8 s | 576 MiB | 120 MiB | 18.8 s | 19.8 s |
| 300 | 9.7 s | 678 MiB | 195 MiB | 20.5 s | 21.0 s |

The ceiling is the largest measured count with start-up of 120 s or less, container memory within
2 GiB (the script counts a reading of 95 % of the limit or more, or an out-of-memory kill, as failing)
and one tenant's identity provisioning of 120 s or less. One Keycloak holds up to `300` tenant realms
in this measurement. Above that, put the smaller tenants in `organization` mode.

To measure again, on the system's own Keycloak version and machine:
`bash scripts/measure-keycloak-realms.sh [--counts 100,300] [--probes 5] [--keep]`.

### Moving a tenant to its own database

A runbook, for a tenant that outgrows the shared database:

1. **Prepare the database.** Run `bootstrap.sql` (and the registry's `context-db-bootstrap.sql`, with
   `-v PROVISIONER_PASSWORD=` the value of the new alias's Secret) in the new database. On a server that
   already holds a context database the role exists and keeps its password: the new alias's Secret holds
   the same value. Add its alias (`elioo.tenancy.databases.<alias>.*`, with its own
   `max-pool-size`) to every service of the context and to its migrator, and roll them out. Nothing
   moves yet: no tenant is placed there.
2. **Suspend** the tenant in the registry. Its requests are refused 403 `TENANT_SUSPENDED`.
   Suspension refuses requests only: a listener still applies the tenant's records, so stop the
   context's consumers for the copy. Wait until the old database's outbox holds no unpublished row of
   the tenant (`SELECT count(*) FROM platform.outbox_event WHERE tenant_id = '<slug>' AND published_at
   IS NULL`, as the app login).
3. **Dump** the schema from the old database in custom format
   (`pg_dump --format=custom --schema=<schema> --file=<file>`; `<schema>` is `t_<slug>` with each `-`
   turned into `_`).
4. **Restore** it into the new database, after provisioning the tenant there (the registry's
   provisioning step, `provision-tenant.sql`'s statements), which already creates the schema, owned by
   `tenant_owner`, with the roles and grants. The dump also holds `CREATE SCHEMA`, which would fail on
   it, so leave that entry out: `pg_restore --list <file>` into a list file, delete its `SCHEMA` line,
   then `pg_restore --use-list=<list> --no-owner --no-acl --role=tenant_owner --dbname=<new database>`
   connected as the context's migrator (`migrator_<service>`; `tenant_owner` is `NOLOGIN`, so nobody
   connects as it, and the migrator is granted it). `--role` makes pg_restore `SET ROLE tenant_owner`
   first, so the tables are `tenant_owner`'s own, and the default privileges, which are keyed to that
   role, give the roles their grants.
5. **Update the placement** of every moved context to the new alias in the registry. Each migrator in
   watch sees the changed placement and migrates the schema there (R8); every service routes the
   tenant's next transaction to the new pool.
6. **Resume** the tenant (`active`) and start the consumers again. Drop the old schema once the move is
   checked. Idempotency keys stay behind and expire; a retry of a request made before the move runs
   again.

### Tests to copy

The isolation tests are the kit's, on both stacks with the same names:

| Test | Where |
|---|---|
| `tenantASeesOnlyItsRows` | `kit/<stack>/tenancy/src/integrationTest/…/tenancy/TenantTransactionIntegrationTest` |
| `queryOutsideTenantTransactionFails` | `TenantTransactionIntegrationTest` |
| `pooledConnectionCarriesNoTenantToNextRequest` | `TenantTransactionIntegrationTest`, run concurrently; reactive adds a cancelled chain (`cancelledChainLeavesNoTenantOnTheConnection`) |
| `schemaQualifiedQueryToOtherTenantIsDenied` | `kit/<stack>/tenancy/…/tenancy/DatabaseRolesIntegrationTest` |
| `refTableReadableNotWritable` | `DatabaseRolesIntegrationTest` |
| `kafkaMessageWithoutTenantGoesToDlt` | `kit/<stack>/tenancy/…/tenancy/TenantMessagingIntegrationTest` |
| `consumerWritesIntoHeaderTenant` | `TenantMessagingIntegrationTest` |
| `idempotencyKeyDoesNotReplayAcrossTenants` | `kit/<stack>/tenancy/…/tenancy/TenantIdempotencyIntegrationTest` |
| `sameUserAndKeyInTwoTenantsAreTwoRequests` | `kit/<stack>/tenancy/…/tenancy/TenantIdempotencyScopeIntegrationTest`, with both isolations |
| `cacheKeyIsTenantScoped` | `kit/servlet/src/test/…/core/cache/CachedLookupTest`, `kit/reactive/src/test/…/core/cache/ReactiveCachedLookupTest` |
| `callerTenantHeaderIsIgnored` | `kit/<stack>/src/integrationTest/…/security/CallerTenantIntegrationTest` (the kit's half); the gateway's half is `platform/gateway/`'s |
| `migrateReportsAndSuspendsAStuckSchema` | `kit/<stack>/tenancy/…/tenancy/MigrateWatchIntegrationTest`: a stuck schema is reported `failed`, by the lock exception's class; the registry, plan 2, then suspends it |

The kit's tenancy suite runs them with the test tenants of `tenancy/test-tenants.json`: `alpha`,
`beta`, `north-clinic` and `delta` (active; `delta` on a database of its own), `gamma` (suspended) and
`omega` (provisioning). A slice copies none of them: its own tests seed in alpha (A slice under
tenancy).

### Reactive

`TenantContext` lives in the Reactor context under `TenantContext.KEY`: admission writes it with
`TenantContext.with(slug)`, and `TenantContext.current()` returns `Mono<Optional<String>>`, reading the
Reactor context first, then a thread-local that `TenantContext.open` binds on a thread with no Reactor
context (a listener, a job); `block()` carries that thread-local into the chain. The transaction manager
reads the tenant from the subscriber's context, so a chain that hops threads keeps it. Spring sets no
per-transaction read-only role on R2DBC, so the `_ro` switch is kit code, and a cancelled chain leaves
no tenant on the connection. Pools connect when first asked: a database being down keeps no other
tenant from being served. A job on the `platform` tables names its database with `TenantDatabases.on`
in its Reactor context.

### Servlet

`TenantContext` is a thread-local, bound with `try (TenantContext.Scope scope =
TenantContext.open(slug))`, and closing the scope restores the outer value. With tenancy on it is a
context-propagation accessor (`TenantContextAccessor`), so a **context-propagating executor** (Spring's
`ContextPropagatingTaskDecorator` on it, or a `ContextSnapshot`) runs the task in the submitter's
tenant. **A plain executor carries no tenant**: database work there fails closed in `no_tenant`, and
a `CachedLookup` there keys by the caller only if the security context came along, else by no tenant.
Keep tenant work on the request thread, decorate the executor, or open `TenantContext` on the other
thread yourself. The
platform database's pool must be reachable at start; the other aliases' pools start without their
database.
A job on the `platform` tables names its database with `TenantDatabases.callOn(alias, work)`.

### Rules

- **Enforced** Under tenancy a tenant entity names no schema: an `@Table` that names one names `ref` (`TenancyArchitectureTest.tenant_entities_name_no_schema`). (accepted: P51)
- **Enforced** A `ref` entity is never a `BaseEntity` and has no `GenericRepository`: the service never writes `ref` (`TenancyArchitectureTest.ref_entities_are_read_only`). (accepted: P51)
- **Enforced** Under tenancy every public method of an application service is `@Transactional`, `readOnly = true` for a read, even one with no persistence port; a `Republisher`'s `topic()` and `republishAll()` are the exception, the second opening a transaction per page itself (`TenancyArchitectureTest.tenant_use_cases_are_transactional`). (accepted: P51)
- **Enforced (kit)** Every `/api` route is exactly one of a tenant route or a platform route, no `public` route is a tenant route, and every platform pattern matches a route, or the service does not start (`RouteRoleCheck`, `RouteTenancyCheckIntegrationTest`). (accepted: P51)
- **Enforced (kit)** `TenancyStartupCheck` refuses the start, naming each setting: `trust-gateway` mode, `spring.liquibase.enabled=true`, a missing or unknown `elioo.tenancy.platform-database`, an outbox other than `platform.outbox_event`; `elioo.tenancy.internal-issuer-base` without `issuer-base`; `spring.application.name` `platform` or `tenant`, which the platform's own topics (`platform.*`, passed with no tenant check) and the tenant flag overrides (`tenant.<slug>.<feature>`) use (`core/config/ServiceNames`, which `FeatureFlagsConfig` checks too, so a service without tenancy refuses them as well); with `rls`, a platform database or a `platform.` outbox or idempotency table (`TenancyStartupCheckTest`, `ServiceNamesTest`). (accepted: P51)
- **Enforced (kit)** Admission on a tenant route: no tenant or a service token is 401 `AUTH_REQUIRED`, any tenant before the directory has caught up, an unknown or provisioning tenant or one with no placement here is 503 `TENANT_NOT_READY` with `Retry-After: 5`, suspended or offboarding is 403 `TENANT_SUSPENDED`, a mode the tenant does not use is 403 `TENANT_MODE_MISMATCH`, removed is 401 (`TenantAdmissionTest`, `TenantAdmissionIntegrationTest`). (accepted: P51)
- **Enforced (kit)** Every transaction with a tenant starts with the three `SET LOCAL` statements, `_ro` when read-only; without one it stays in `no_tenant` and fails; a tenant change inside a transaction is refused (`TenantTransactionIntegrationTest`). (accepted: P51)
- **Enforced (kit)** The app login holds tenant roles `WITH INHERIT FALSE, SET TRUE` only: another tenant's schema is 42501, `ref` is read-only to it, and the `platform` tables show a tenant its own rows (`DatabaseRolesIntegrationTest`, `PlatformRlsIntegrationTest`). (accepted: P51)
- **Enforced (kit)** A record without a `tenant-id` slug, or for a removed tenant, goes to the dead-letter topic at its first attempt; a record is applied in its header's tenant (`TenantMessagingIntegrationTest`); a record of a `platform.*` topic passes unchanged with no tenant bound (`TenantRecordInterceptorTest`). (accepted: P51)
- **Enforced (kit)** Nothing is applied for a tenant before the directory has caught up: a record of a service topic waits in place (`TENANT_NOT_READY`), its listener never run, and so does one for a tenant the directory does not hold, with `isolation=rls` as with `schema`; admission, realm issuers and the tenant routing answer `TENANT_NOT_READY` until then (`TenantDirectoryCatchUpIntegrationTest`, `RlsIsolationIntegrationTest`, `TenantRecordInterceptorTest`). (accepted: P51)
- **Enforced (kit)** A migrate deploy logs one line per database and per tenant schema and a summary, names a failure by its class, and exits 0, 1 or 2; watch reports every schema on `platform.tenant-migration.v1` (`MigrateTenantsIntegrationTest`, `MigrateWatchIntegrationTest`). (accepted: P51)
- **Convention** The tenant comes from the verified token only; never from a header, path, query, body or baggage. (accepted: P51)
- **Convention** Service tokens call platform routes only; a call to another service's tenant route relays the user's token. (accepted: P51)
- **Convention** A `tenant/` changeset only adds (expand, then contract); a column or table is removed in a later release, once no running code reads it. (accepted: P51)
- **Convention** A `MigrationStep` is safe to run again, and one whose `afterTenantSchema` touches an object shared between schemas serialises itself. (accepted: P51)
- **Convention** Under tenancy every Kafka listener is a `@KafkaListener` on a kit container factory, one record at a time: a hand-built container or a batch listener binds no tenant. (accepted: P51)
- **Convention** With `isolation=schema` a route that takes an `Idempotency-Key` is a tenant route: on a platform route the claim has no tenant transaction and fails. (accepted: P51)
- **Convention** Each database alias states its own `max-pool-size`; a tenant's own database is onboarded with its size (P36). (accepted: P51)
- **Convention** [servlet] Tenant work stays on the request thread, runs on an executor decorated with `ContextPropagatingTaskDecorator`, or the other thread opens `TenantContext` itself: a plain executor runs with no tenant. (accepted: P51)
- **Convention** `elioo.tenancy.isolation=rls` is set in the service's own `tenancy.properties`, never in `application.properties`, with the `isolation=schema only` blocks removed. (accepted: P51)
- **Convention** The migrator runs with `terminationGracePeriodSeconds` of 40 or more, so a watch ends its running migrations and reports. (accepted: P51)
