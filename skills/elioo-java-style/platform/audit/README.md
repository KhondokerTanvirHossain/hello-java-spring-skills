# Audit service

The platform's audit and activity store (GUIDE §17). One small service, one replica, its own Postgres,
shared with nothing.

## What it stores, and who reads it

- **Audit rows.** Every change to a record of an audited service (and every sensitive read), as the
  service published it on its `<service>.audit.v1` topic: who, what, when, before and after, why. Each
  row is chained to the one before it in its stream (`hash = SHA-256(prev_hash || canonical JSON)`), so an
  edited or removed row breaks the chain, and a signed daily digest of every stream's head is written
  outside the database. The one removal that does not break a chain, a tenant's streams removed whole with
  tenancy on, is recorded in the chain itself and reported by verify as removed (see "Tenants").
- **Activity records.** One record per request that passed the gateway (`gateway.activity.v1`): caller,
  method, route (no query string, ids masked), status, time. Kept shorter than audit rows.
- **Quarantine.** A record the service cannot store (unparseable, claims to be the console, repeats a
  JSON key) is kept as raw bytes in `audit_quarantine`, never dead-lettered. The one exception is a record
  of a tenant removed whole: it is dropped and counted (`audit.removed-tenant.dropped`), never quarantined.
- **Readers.** Auditors (support for disputes, the regulator's liaison) through the console, signed in
  with the realm role `auditor`. Every sign-in, refused sign-in, search, export, verify, digest download and
  refused read (`ACCESS_REFUSED`: another tenant's rows, a platform page) is itself an audit row, written before
  the result is returned. Nobody else reads it; no service calls it. A verify of every stream runs one at a time and an
  entity's verify two at a time (each reads every digest and walks whole streams on a pooled connection); one more is
  asked to wait (409) and is not recorded.

It is internal only and **never routed by the gateway**.

Build and prove it with `bash scripts/build-audit.sh` (unit and integration tests, Checkstyle; log in
`build/audit-logs/`); `--image [TAG]` builds the image only, and `--up [--demo servlet|reactive]` runs the smoke,
`tests/audit/up.sh`, beside a demo's compose stack. `compose.yml` here is a local stack: Postgres, the migration and
the service, without Kafka.

`core/` holds copies of the kit's servlet files, rendered with `{{root}}` = `com.elioo.audit` and kept byte-identical,
except the audit's own: the quarantine in place of a dead-letter topic (`core/messaging`: `BatchErrors`,
`BatchListenerConfig`, `KafkaResultSender`, `ListenerErrors`, `Quarantine`, `QuarantineRecoverer`, `ResultSender`, and
the drifts `CloudEventHeaders`, `MessagingErrorConfig`, `TransientFailures`), `ErrorCode` (no tenancy codes), and the
tests that follow from those. The kit's cached lookups (`core/cache`) are not copied: the service has no lookup to cache.

## Environment variables

Secrets arrive by reference (Kubernetes `secretKeyRef`, or the platform's secret store), never in a file.

| Variable | Default | Meaning |
| --- | --- | --- |
| `AUDIT_DB_URL` | none (required) | JDBC URL of the audit database |
| `AUDIT_DB_USER`, `AUDIT_DB_PASSWORD` | none (required) | the runtime user (SQL below) |
| `AUDIT_DB_MIGRATION_USER`, `AUDIT_DB_MIGRATION_PASSWORD` | none | the owner; read only by the migrate and retention run modes, never given to the service |
| `AUDIT_TOPICS` | empty | the audit topics to consume, comma-separated; listed topics need `MESSAGING_ENABLED=true` |
| `ACTIVITY_TOPIC` | `gateway.activity.v1` | the activity topic |
| `AUDIT_RETENTION` | `7y` | how long an audit row is kept, counted from its `occurred_at`: a period (`7y`, `180d`; months are `m`), at least a year and at most 100 years (every digest is object-locked for it, and nobody can shorten that); either side refuses the start, naming the property. In Kubernetes from the `audit-retention` ConfigMap, for the Deployment and the retention CronJob alike |
| `ACTIVITY_RETENTION` | `180d` | how long an activity record is kept: a period as above (`6m` is six months, never minutes), at least 31 days (`1m` is refused: a month can be 28) and at most 2 years (a longer need is the audit trail's); from the same ConfigMap |
| `AUDIT_DIGEST_DESTINATION` | none (required) | `s3://bucket/prefix` (object-locked bucket) or `file:/dir` |
| `AUDIT_DIGEST_KEY` | none (required) | HMAC-SHA-256 key, at least 32 bytes; a shorter one refuses the start |
| `AUDIT_DIGEST_S3_ENDPOINT`, `AUDIT_DIGEST_S3_REGION` | empty | S3-compatible endpoint; region (empty is the SDK's chain). S3 credentials come from the AWS default chain |
| `AUDIT_DIGEST_CRON` | `0 30 2 * * *` | the daily digest, 02:30 (Spring cron, always UTC: the zone is set in the code) |
| `AUDIT_VERIFY_CRON` | `0 0 3 * * *` | the daily verification, 03:00 (UTC like the digest; the retention CronJob is pinned to `Etc/UTC`) |
| `AUDIT_VERIFY_SOCKET_TIMEOUT` | `15m` | how long a verification waits on the database for one answer, in place of the pool's 60 s socket timeout (set on its own connection; `0` is no bound) |
| `AUDIT_TRACE_URL_TEMPLATE` | empty | link to the tracing backend, with `{traceId}` in it |
| `AUDIT_CONSOLE_ENABLED` | `true` | `false` for a Firebase system (below) |
| `AUDIT_OIDC_ISSUER_URI` | empty | the realm's issuer; every ID token's `iss` is checked against it |
| `AUDIT_CONSOLE_CLIENT_ID`, `AUDIT_CONSOLE_CLIENT_SECRET` | `audit`, empty | the confidential client `<system>-audit` |
| `AUDIT_SESSION_IDLE` | `30m` | an idle console session ends |
| `AUDIT_SESSION_MAX` | `8h` | a console session ends this long after its sign-in, however busy; the roles are read at sign-in, so a role taken away in the identity provider takes effect at the next sign-in, at most this much later |
| `AUDIT_COOKIE_SECURE` | `true` | `false` only for a local run over plain HTTP |
| `AUDIT_EXPORT_TIMEOUT` | `10m` | the longest a CSV export may stream |
| `AUDIT_TENANCY_ENABLED` | `false` | `true` for a multi-tenant system: the console is per tenant, and the service answers the registry's `remove-audit` and `export` commands (needs the next two). The migrate run reads it too, and grants the runtime user the tenant removal only when `true`: give the migrate Job the Deployment's value |
| `AUDIT_TENANT_ISSUER_BASE_URI` | empty | the base of the tenant realms' issuers, ending in `/`: tenant `acme`'s is `<base>t-acme` (`t-` is the realm prefix) |
| `AUDIT_TENANT_EXPORT_DESTINATION` | empty | where a tenant's export goes: `s3://bucket/prefix` (the digests' S3 endpoint, region and credential chain) or `file:/dir` |
| `AUDIT_TENANT_ORGANIZATION_SCOPE` | `true` | with tenancy on, the platform sign-in asks for `openid organization`, so an organization tenant's auditor gets its `tenant_id`; `false` only for a platform realm without organizations |
| `MESSAGING_ENABLED` | `false` | `true` where the service consumes |
| `KAFKA_BOOTSTRAP_SERVERS` or `SPRING_KAFKA_*` | `localhost:9092` | brokers; production sets `SPRING_KAFKA_SECURITY_PROTOCOL`, the SASL and truststore variables of `platform/kafka/GO-LIVE.md` |
| `SERVER_PORT` | `8080` | HTTP port |
| `DB_POOL_MAX_SIZE`, `DB_POOL_CONNECTION_TIMEOUT` | `10`, `3000` | the pool |
| `HTTP_CLIENT_MAX_CONNECTIONS`, `HTTP_CLIENT_PENDING_ACQUIRE_MAX_COUNT`, `HTTP_CLIENT_CONNECT_TIMEOUT`, `HTTP_CLIENT_RESPONSE_TIMEOUT` | `50`, `100`, `2s`, `5s` | the outbound HTTP client pool (kit default). Its only calls are the console's sign-in calls to the identity provider (token, ID-token key set, userinfo), bounded by these timeouts and observed (span, `http.client.requests`); discovery keeps Spring Security's own 30 s bounds. The token call is built from the kit's `RestClient.Builder`; Spring Security takes only a `RestOperations` for the key set and userinfo, so those two are `RestTemplate`s on the kit's request factory with the application's `ObservationRegistry` |
| `SHUTDOWN_PHASE_TIMEOUT` | `50s` | each shutdown phase; keep `terminationGracePeriodSeconds` above twice this |
| `TRACING_SAMPLING` | `1.0` | share of root traces kept |
| `APP_LOG_LEVEL` | `INFO` | log level of `com.elioo.audit` |
| `SERVICE_VERSION`, `DEPLOYMENT_ENVIRONMENT`, `OTEL_EXPORTER_OTLP_ENDPOINT` | `unknown`, `unknown`, `http://localhost:4318` | telemetry |

**Explicit OIDC endpoints.** The issuer alone is enough where the service reaches the identity provider
at the same address the browser does. Where it does not (a container, an internal address), keep
`AUDIT_OIDC_ISSUER_URI` as the address the ID token names and add the three endpoints as environment
variables: `SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KEYCLOAK_AUTHORIZATION_URI` (the browser's address),
`..._TOKEN_URI` and `..._JWK_SET_URI` (the service's address). The registration is read when the first
auditor signs in, so an identity provider that is down stops sign-in and nothing else.

**Do not set `SPRING_AUTOCONFIGURE_EXCLUDE`.** `application.properties` excludes Boot's OAuth2 client
auto-configuration (the run modes have no identity provider to ask); an environment variable of that name
replaces the whole list, and the service then reads the endpoints at start in every run mode.

## Run modes

The image's argument selects the mode; none serves. Every mode records itself in the `console` stream, except
migrate; retention writes its `RETENTION` row after its work, with what it made, dropped and pruned (on a failure,
what it dropped before it). Verify and the exports need the digest destination and key; migrate and retention
do not (the owner's runs never hold the signing key). One-shot modes log to **stderr**; stdout is the run's
result. Exit 0 done, 1 failed or a problem found, 2 usage error.

| Argument | Runs as | Does |
| --- | --- | --- |
| `--elioo.audit.migrate` | owner | Liquibase: the schema, the grants (the tenant removal's from `AUDIT_TENANCY_ENABLED`). Once per release, before the new version rolls out, and again after `AUDIT_TENANCY_ENABLED` changes |
| `--elioo.audit.retention-run` | owner | creates the coming months' partitions, drops those past retention, prunes `audit_dedupe` and `audit_quarantine`, writes anchors; records a `RETENTION` row (actor `system:retention`) |
| `--elioo.audit.verify --elioo.audit.operator=<id>` | runtime | verifies every chain against the database and the digests; report on stdout or `--elioo.audit.out=<file>` |
| `--elioo.audit.export=subject:<uuid>\|entity:<type>:<uuid>\|actor:<id> --elioo.audit.operator=<id>` | runtime | the console's CSV to a file; optional `--elioo.audit.from`, `--elioo.audit.to`, `--elioo.audit.out` |
| `--elioo.audit.tenant-export=<slug> --elioo.audit.operator=<id>` | runtime | one tenant's export zip to a file (see "Tenant export"); optional `--elioo.audit.out` |

Schedule apart: the service verifies at 03:00 (`AUDIT_VERIFY_CRON`) and the retention CronJob runs at 03:30.
They must not overlap. Retention takes locks with a 10 s `lock_timeout`; a run that meets a long verify fails
(exit 1) and runs again the next day. If a verify takes longer than 30 minutes, move one of the two.

## Tenants

With `AUDIT_TENANCY_ENABLED=true` the audit trail is per tenant (T§5.6, R7, R8). The default is off, and then the
service and its console are exactly what they were.

- **Streams.** A record whose `tenant-id` header holds a slug is chained in its own stream, `<slug>/<topic>:<partition>`,
  with `tenant_id` set. A record without the header keeps today's stream and no tenant. The header is honoured
  whatever the switch says.
- **The console shows one tenant at a time.** The tenant is the `tenant_id` claim of the ID token (a plain string).
  - A tenant's auditor signs in on the registration `tenant-<slug>` (`/oauth2/authorization/tenant-<slug>`): the
    same client id and secret as the realm's, with the scope `openid`, against `AUDIT_TENANT_ISSUER_BASE_URI` + `t-` + the slug. The
    ID token's `tenant_id` must be that slug, or the sign-in is refused (`tenant_mismatch`) and recorded as
    `SIGN_IN_REFUSED`. At most 1000 registrations are kept in memory.
  - A user with a `tenant_id` reads that tenant's audit rows and activity records, search and CSV alike. Asking
    for another tenant with the `tenant` parameter is 403 with the refused page, recorded as an `ACCESS_REFUSED` row
    (the path, the tenant asked for and the reason), and a search is recorded with its tenant.
  - An organization tenant's auditor (an organization member with the realm role `auditor` in the platform realm,
    which is the shared realm) signs in on the platform console itself (`/oauth2/authorization/keycloak`). With
    tenancy on that registration asks for `openid organization`, so Keycloak lets the member pick the organization
    (when they belong to more than one), and the console's tenant is the ID token's `tenant_id`: that organization's
    slug. It needs the overlay's `TENANCY=shared-realm` run on the platform realm, which makes `organization` an
    optional scope of the audit console's client. `AUDIT_TENANT_ORGANIZATION_SCOPE=false` keeps the scope `openid` (only
    for a platform realm without organizations, where Keycloak would refuse it); tenancy off is `openid` whatever it says.
  - The realm role `platform-auditor` (the platform's realm, no `tenant_id`) reads one tenant at a time: the
    `tenant` field is required, a slug, or `-` for the rows with no tenant. On search, export and an entity's verify
    alike. The slug must be a tenant the service has seen (a stream of its own, an activity record, or a removal):
    the service holds no list of tenants, and a slug it has never seen (a typo) is 400 with no row written, so it
    starts no `<slug>/console` that no removal would ever take away.
  - An `auditor` without a `tenant_id` reads the rows with no tenant only. A `tenant_id` claim that is present but is
    not a tenant slug (blank, a list, `-`) is refused, never read as no tenant.
  - The platform-auditor role is read from the sign-in's mapped authorities (`realm_access.roles`), and is admitted
    only with tenancy on; with it off the console admits `auditor` alone, as before.
  - The digests and quarantine pages hold every tenant's data: with tenancy on only the platform-auditor reads them
    (403 for the rest, and no link). A tenant user's verify covers their own tenant's streams only; the
    platform-auditor's verify of every stream covers them all. Every verify, whatever its scope, also lists each
    digest file that does not parse or whose signature fails, by its file name, as `DIGEST_SIGNATURE_INVALID`, and is
    then not intact: such a file may have named a stream in scope.
- **The console's own rows about a tenant are the tenant's.** A tenant user's sign-in, refused sign-in, search, export,
  verify and `ACCESS_REFUSED`, and the platform-auditor's search, export or entity verify of one tenant, are rows of that tenant's
  stream `<slug>/console`, with `tenant_id` set: the tenant's auditor sees who read their data, an auditor of no tenant
  or of another tenant never does, and the rows go with the tenant's other streams at removal and are in its export.
  `console` keeps the platform's own rows: the platform-auditor's sign-in and every-stream verify, an auditor's of no
  tenant (and a read of `-`), a refusal for an unusable `tenant_id` claim, the digests, the run modes, the registry's
  export and `TENANT_STREAMS_REMOVED`. The export run mode's row is the platform's too, with the subject, entity or
  actor it exported: the run reads every tenant's rows, and the row is the only record of what left the system;
  `console` is read by the platform realm's auditors only. An action about a removed tenant is refused: a page answers 403 with the refused
  page, a sign-in fails (`tenant_removed`), nothing of the tenant is written or read, and one refusal row
  (`ACCESS_REFUSED`, or `SIGN_IN_REFUSED` for a sign-in) goes to `console`, naming the tenant, the action and the reason
  only. Console rows written before this rule are in `console` and stay there: a chain is never rewritten. A console
  write waits at most 5 s for the tenant's lock, which a removal holds through its whole delete: past that the page
  answers 503 (try again), rather than hold a pool connection the ingest shares until the removal ends. The ingest
  waits as long as it takes.
- **Removal.** The registry's `remove-audit` command deletes the tenant's streams whole, `<slug>/console` among them, and
  records each stream's last head, so a digest signed earlier still verifies (`audit.remove_tenant_streams`). The function itself writes a
  `TENANT_STREAMS_REMOVED` row to the `console` stream in the same transaction (actor `db:<the database login>`, type
  `SYSTEM`; the tenant, the command id and each removed head as `head:<stream>` = `<seq>:<hash>`), so no removal exists
  without its row, whoever called it. Verify then names each removed stream `removed by command <id> at <time>`, never
  intact; a verification with no problem and removed streams reads `NO PROBLEM, n REMOVED`. Every removal also writes the tenant
  to `audit.removed_tenant`, whether it had streams or only activity records or nothing, and a later record of that
  tenant is dropped and counted (`audit.removed-tenant.dropped`). The removal, a tenanted record's append and a tenanted
  record's quarantine take the same per-tenant lock (`pg_advisory_xact_lock(hashtext('audit-tenant:<slug>'))`), so a
  record is either stored or quarantined before the removal and removed with the rest, or dropped; none slips in
  between. A record of no tenant takes no lock.

## Tenant export

The registry asks for a hand-over with an `export` command on `platform.tenant-command.v1`; the service writes
`<destination>/<slug>/<commandId>/audit-audit.zip` and answers on `platform.tenant-command-result.v1` with the object's
location, the SHA-256 of the zip (hex) and its size. An object is never replaced: the same command again is answered
`failed` with the error `exists`. The zip holds:

| File | What |
| --- | --- |
| `audit-events.csv` | every audit row of the tenant, oldest first, the console's columns; with them the tenant's console rows (`<slug>/console`) |
| `activity-records.csv` | every activity record of the tenant, oldest first |
| `verification.json` | the tenant's chains as of the export: `{"intact", "streams": [{"stream", "rows", "firstBrokenSeq", "problem", "removal"}], "verifiedAt"}`; `removal` is `{"commandId", "removedAt"}` for a stream removed with its tenant, else null |
| `manifest.json` | `{"tenantId", "service", "context", "commandId", "createdAt", "files": [{"name", "rows", "sha256"}]}` |

The chains are verified first and each stream's audit rows are read only up to the seq its verification saw, so
`verification.json` certifies the `audit-events.csv` it ships with; the unchained activity records are read as they are.
A chain that does not verify is exported as it is, with `"intact": false`; the export still succeeds. A digest file
that does not parse or whose signature fails is listed in `streams` by its file name, as `DIGEST_SIGNATURE_INVALID`,
and the export is then not intact. Each export is
an `EXPORT` row of the `console` stream, written first. Without the registry, `--elioo.audit.tenant-export=<slug>`
writes the same zip to `--elioo.audit.out` (default `./audit-tenant-<slug>-<time>.zip`; an existing file is never
replaced), for the operator named by the required `--elioo.audit.operator`; it needs no tenancy settings.

## Adding a service's topic

1. The service sets `elioo.audit.enabled=true` in its own committed `messaging.properties` (GUIDE §17).
2. Add `<service>.audit.v1` to `AUDIT_TOPICS` (comma-separated) and redeploy the audit service.
3. Add its topic file `platform/kafka/strimzi/topics/<service>.audit.v1.yaml` (copy `appointment.audit.v1.yaml`:
   3 partitions, delete, 7 days) and list it in `strimzi/kustomization.yaml` and `strimzi/one-node/kustomization.yaml`.
4. Add `write` and `describe` on that topic to the service's `KafkaUser` (`strimzi/users/<service>.yaml`).
5. Add `read` and `describe` on it to the audit `KafkaUser` (`strimzi/users/audit.yaml`).
6. Apply the topic and both users before the service runs with `elioo.audit.enabled=true`.

## The database users

Two users on the audit database, which no other service uses.

```sql
-- the owner: migrate and retention run modes only
CREATE ROLE audit_owner LOGIN PASSWORD '<from the secret store>';
ALTER DATABASE audit OWNER TO audit_owner;
REVOKE ALL ON DATABASE audit FROM PUBLIC;
-- the runtime user: the service
CREATE ROLE audit_app LOGIN PASSWORD '<from the secret store>';
GRANT CONNECT ON DATABASE audit TO audit_app;
```

The migrate run mode grants the runtime user `INSERT, SELECT` on `audit_event`, `activity_record`,
`audit_quarantine` and `audit_dedupe`, `SELECT` only on `chain_anchor`, `tenant_removal` and `removed_tenant`, and
`SELECT, INSERT, UPDATE` on `stream_head`. It has no `DELETE`, no other `UPDATE`, no `TRUNCATE`: the runtime user
cannot edit an audit row, or remove one by itself.

Who can remove rows, and how it shows:

- **The runtime user, with tenancy on only**: one tenant's rows whole, by `audit.remove_tenant_streams` (the
  registry's `remove-audit` command calls it; so can anyone holding the runtime user's credentials). Each migrate
  grants it `EXECUTE` when `AUDIT_TENANCY_ENABLED=true` and revokes it otherwise, so the migrate Job must carry the
  Deployment's value. It shows: the function writes a `TENANT_STREAMS_REMOVED` row (actor `db:<login>`) to the
  `console` stream in the removal's own transaction, records each removed head in `tenant_removal`, and verify reports
  each removed stream as removed by that command, never intact. A digest signed before the removal still checks
  against the recorded head.
- **The owner** (the migrate and retention runs, and whoever holds its credentials): anything, as the database's
  owner. Retention drops whole months and anchors them; any other change by the owner breaks a chain or a signed
  digest head, which the verifier reports. Only the owner drops partitions and writes the anchors that stand for them, in the
retention run; the verifier trusts an anchor only over rows old enough for retention to have dropped them: every valid
digest counts as a head for every stream (the one it lists, else 0), and the newest one signed before those rows
(head below the gap) must be older than the retention bound. The one case left open: rows removed before any
digest was signed after them, while every digest signed is older than the bound.

## Erasure

Audit rows are not erased on request. They stay for `AUDIT_RETENTION` (default 7 years), then their monthly
partition is dropped. That retention is the one place a jurisdiction's rule is applied: set it to what the
law of the system's jurisdiction requires. Values that are secrets never reach the audit trail (`@AuditSecret`
fields are dropped before publishing).

## Firebase systems

A system on Firebase has no Keycloak, so no console sign-in. Set `AUDIT_CONSOLE_ENABLED=false`: the service
still ingests, signs digests and verifies on schedule. Export (the console's search, as CSV), verify and tenant
export are run modes, started as one-off Kubernetes Jobs by a named operator (`--elioo.audit.operator=<id>`), each recorded in the `console` stream. The manifests run with a read-only root filesystem: a Job that writes a file (`--elioo.audit.out`, an export) must mount a writable volume at that directory, because the run writes a temporary file beside the target and moves it into place.

## Alerts

- `audit.quarantine.records` greater than 0: a record was set aside; look at it.
- `audit.chain.intact` not equal to 1 (after the first verification): a verification found a broken chain
  (0), or failed before it could check every chain (0, and `audit.verify.failures` counts it): the database
  or the digest destination could not be read.
- `audit.digest.last-written` stale (older than a day and a half): digests have stopped.
- `elioo.messaging.retries{kind=poison}` growing: an activity batch is stuck and the partition stalls.
- Consumer-group lag of `audit` and `audit-activity` above 0 for more than an hour (or the oldest unconsumed
  record older than an hour), from Kafka Exporter: ingest has stalled. The audit topics keep 7 days; a record
  not consumed by then is lost.

## Deploying

`k8s/` holds the manifests: `deployment.yaml` (one replica, `Recreate`), `service.yaml`, `ingress-internal.yaml`
(an internal ingress class; the public gateway never routes it), `networkpolicy.yaml`, `migrate-job.yaml`,
`retention-cronjob.yaml` and `retention-configmap.yaml` (the two retentions, which the Deployment and the CronJob both
read from it, so they never drift). Digests need an **object-locked bucket** in production; MinIO is only for tests and
local runs. Follow `GO-LIVE.md`.

**The digest bucket's credential.** The service writes digests, reads them back to verify and to offer them
for download, and lists them; it never deletes one. Grant exactly, on the bucket and the prefix of
`AUDIT_DIGEST_DESTINATION`: `s3:PutObject` and `s3:PutObjectRetention` (each digest is written with a
compliance-mode retention) on `arn:aws:s3:::<bucket>/<prefix>*`, `s3:GetObject` on the same objects, and
`s3:ListBucket` on `arn:aws:s3:::<bucket>` with the condition `StringLike` on `s3:prefix` = `<prefix>/audit-heads-*` (the service lists with the prefix
`<prefix>/audit-heads-`; a literal `<prefix>` condition denies that call; with no prefix, `audit-heads-*`). No `s3:DeleteObject`,
no `s3:BypassGovernanceRetention`, nothing on other prefixes.
