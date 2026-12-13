# Tenant registry

The registry is the one place that knows which tenants exist and what each one needs, and the one service that makes a
tenant real: its identity, its database schemas, its flags and its first admin, and, at the end, its complete removal
(GUIDE §18, P51). It is internal: a NetworkPolicy and an internal ingress, never the public gateway. Every `/api/**` call
and every console page needs the realm role `platform-admin`; only `/actuator/health` is open.

## What it does

- Keeps a record per tenant and publishes it on `platform.tenant.v1` (compacted, key = slug). The gateway, the audit
  service, the flags server and every service's migrator read that topic.
- Provisions a tenant in six steps and offboards one in nine, each step idempotent, a failed one waiting for a person's
  `retry`.
- Asks every service to migrate a new tenant's schema and waits for each service's report; asks every service to export
  a leaving tenant's data and waits for each answer.
- Hands a person two things shown once and stored nowhere: an API client's secret and a first admin's temporary password.
- Shows all of it on a console for platform admins and keeps its own append-only history of what was done, by whom.

## The record

A tenant is one row (`registry.tenant`) and its hosts. The event on `platform.tenant.v1` is the contract's JSON
(`src/main/resources/tenancy/platform.tenant.v1.schema.json`): `id`, `name`, `modes`, `identity` (`realm`,
`organizationId`, `clientIds`), `hosts`, `placements` (per context: the database alias and the schema `t_<slug>`),
`status`, `plan`, `offboarding`, `limits` and `updatedAt`.

| Field | Meaning |
|---|---|
| `id` | The slug: `a-z`, `0-9`, single hyphens, 2 to 31 characters, starting with a letter and not ending with a hyphen. It never changes. |
| `status` | `provisioning`, `active`, `suspended`, `offboarding`, `removed`. Moves: provisioning to active or offboarding; active to suspended or offboarding; suspended to active or offboarding; offboarding to removed. |
| `modes` | `realm`, `organization`, `api-client`. `realm` and `organization` exclude each other. |
| `hosts` | With `realm`: `<slug>.<base-domain>` first, then custom hosts. |
| `placements` | The database alias of each bounded context; a missing one takes the context's default. One database holds at most one context of a tenant. |
| `offboarding` | The policy, set at creation or by PATCH until offboarding begins: `exportRequired` (default true), `graceDays` (90), `dataRetentionDays` (0), `auditRetention` (`with-data` or a period such as `P2Y`). |
| `limits` | `requestsPerSecond`, the registry's default (50) when absent. |

A removed tenant's record stays on the topic as proof; it is never tombstoned, and a republish writes it again with the rest. It keeps its hosts too: the record proves
which hosts the removed tenant had, and a host of a removed tenant is never given to a new tenant (the claim on it is
permanent; a new tenant uses another host).

## The processes and their steps

The engine runs on one replica (one writer). A `waiting` step is looked at every `REGISTRY_STEP_POLL` (default `5s`); a
step is never retried by itself: a failed one waits for `POST /api/tenants/{id}/retry`. A step found `running` at the
start of a pass (left by a stop, or by a step whose outcome could not be written while the database was away) is set back
to `pending` and runs again, with its attempt, so the steps must be safe to run twice (they are).

Provisioning, from `POST /api/tenants`:

1. `identity` creates what the modes need in Keycloak through the overlay (a realm `t-<slug>`, an organization, an API
   client `api-<slug>`).
2. `database` creates the tenant's schema and roles in each context's database as `tenant_provisioner`.
3. `migrate` publishes the tenant as `provisioning` and waits until each service has reported on each context it uses
   on `platform.tenant-migration.v1` (`succeeded`, with `at` on or after the attempt's start, or received after it with
   `at` at most 30 s before it: a migrator's clock may be a little behind the registry's). A `failed` report fails the
   step; one after the tenant is `active` suspends it.
4. `seed-flags` gives the tenant its flags at the flags server (skipped without a flags server).
5. `seed-admin` makes the first admin and the role `admin`.
6. `activate` makes the tenant `active` and publishes it.

Offboarding, from `POST /api/tenants/{id}/offboard`:

1. `export` asks every service holding the tenant for its data on `platform.tenant-command.v1` (skipped when
   `exportRequired` is false). A failed export can be retried, or skipped (below).
2. `handover` waits until a `platform-admin` confirms the export was handed over (skipped without an export).
3. `grace` waits until `offboardingStartedAt + max(graceDays, dataRetentionDays)` days, and never before the hand-over.
4. `drop-database` drops the tenant's schemas and roles.
5. `delete-identity` deletes the realm, or the organization and each former member who belongs to no other, and the API client.
6. `delete-flags` removes the tenant's flags.
7. `delete-audit-with-data` removes the audit streams at once when `auditRetention` is `with-data`.
8. `mark-removed` makes the tenant `removed` and publishes it.
9. `delete-audit-after-retention` removes the audit streams after the period, when there is one.

**Skipping a failed export.** A service that never answers, or answers `failed` on every attempt, keeps the tenant
offboarding with all its data: a retry sends a new command and fails again. When a platform admin decides the data leaves
without that export, `POST /api/tenants/{id}/export/skip` with `{"reason": "..."}` (1 to 500 characters; the console's
"Skip export" button) marks the failed `export` step skipped, records `EXPORT_SKIPPED` with who and why in the history, and
the engine goes on: `handover` skips (nothing to hand over, even the answers that did succeed), and `grace` waits for the
grace period alone. It is 409 unless the `export` step has failed. Use it only when the tenant has agreed to leave without
its copy, or after the failing service's owners confirm it cannot export the tenant; a temporary outage is a `retry`.

## The API

Base path `/api/tenants`; every answer is `{"data": …, "message": …}`; an error carries its code. The token is a bearer
token from the platform realm with the realm role `platform-admin` in `realm_access.roles`, and **`aud` must hold the
system audience**: the registry refuses a token whose `aud` lacks `REGISTRY_JWT_AUDIENCE`, and that value must equal the
Keycloak overlay's `SYSTEM_AUDIENCE`. The registry console's client and every client the overlay manages carry the
audience scope; a client you make by hand does not. The smoke (`tests/tenant-registry/up.sh`) makes a user, gives it
`platform-admin`, and signs it in through the overlay's own test client `<SYSTEM_AUDIENCE>-conformance` (direct grants;
dev and staging only, the overlay refuses it in prod). A person signing in to the console gets a token with the same claims.

```sh
KC=https://auth.example.org/realms/elioo     # the platform realm
REG=https://tenants.internal.example.org

# The platform-admin token (the smoke's way; use your own client that carries the audience scope).
TOKEN=$(curl -s "$KC/protocol/openid-connect/token" -d grant_type=password -d client_id=elioo-api-conformance \
  --data-urlencode client_secret="$CLIENT_SECRET" -d username=smoke-admin --data-urlencode password="$PASSWORD" \
  -d scope=openid | jq -r .access_token)
AUTH="Authorization: Bearer $TOKEN"

# Create: 201 and the tenant, status provisioning.
curl -s -X POST "$REG/api/tenants" -H "$AUTH" -H 'Content-Type: application/json' -d '{
  "id": "smoke-a", "name": "Smoke A", "modes": ["realm", "api-client"],
  "firstAdmin": {"username": "admin-smoke-a", "email": "admin@smoke-a.example.org"},
  "apiClient": {"auth": "client-secret"}}'

# Every answer about one tenant has data.status: the actions (suspend, resume, offboard, PATCH, a placement move) answer the
# record itself, GET, retry, handover and export/skip answer the record plus its steps.
# Read: data.status (also data.tenant.*, the whole record), and data.steps[] (process, step, state: pending, running, waiting, done, failed, skipped).
curl -s "$REG/api/tenants/smoke-a" -H "$AUTH" | jq '.data.status, (.data.steps[] | [.step, .state])'
curl -s "$REG/api/tenants?status=active" -H "$AUTH"

# A new API secret, shown once and kept nowhere; the old one stops working.
curl -s -X POST "$REG/api/tenants/smoke-a/credential" -H "$AUTH"                     # data.clientId, data.clientSecret
curl -s -X POST "$REG/api/tenants/smoke-a/first-admin/password" -H "$AUTH"           # data.username, data.temporaryPassword

# Suspend (a reason is required), resume.
curl -s -X POST "$REG/api/tenants/smoke-a/suspend" -H "$AUTH" -H 'Content-Type: application/json' -d '{"reason": "unpaid"}'
curl -s -X POST "$REG/api/tenants/smoke-a/resume" -H "$AUTH"

# Change the offboarding policy (refused once offboarding has begun), then offboard.
curl -s -X PATCH "$REG/api/tenants/smoke-a" -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"offboarding": {"exportRequired": false, "graceDays": 0}}'
curl -s -X POST "$REG/api/tenants/smoke-a/offboard" -H "$AUTH"                       # then poll GET data.status until removed

# Confirm the hand-over of an export (the handover step waits for it), retry failed steps, move a placement (suspended only),
# publish every tenant again (removed ones too, as proof).
curl -s -X POST "$REG/api/tenants/smoke-a/handover" -H "$AUTH" -H 'Content-Type: application/json' -d '{"note": "sent by the account manager"}'
curl -s -X POST "$REG/api/tenants/smoke-a/retry" -H "$AUTH"
curl -s -X POST "$REG/api/tenants/smoke-a/export/skip" -H "$AUTH" -H 'Content-Type: application/json' -d '{"reason": "the tenant agreed"}'
curl -s -X PUT "$REG/api/tenants/smoke-a/placements/clinic" -H "$AUTH" -H 'Content-Type: application/json' -d '{"database": "clinic-2"}'
curl -s -X POST "$REG/api/tenants/republish" -H "$AUTH"
```

PATCH takes `name`, `plan`, `requestsPerSecond`, `addHosts`, `removeHosts` (realm mode; the default host stays) and
`offboarding`. A change of hosts runs the overlay for the tenant's realm before it answers (10 to 40 s), which adds the new
hosts' redirect URI, post-logout URI and web origin to the gateway client; the overlay removes nothing, so the registry then
takes a removed host's three entries off the client itself (an entry not built from `keycloak.gateway-origin`, one an
operator added, stays), and the history's `hosts-synced` row lists what it removed. When that fails the change is stored,
the answer says so, and the next PATCH of hosts runs it again. `REGISTRY_STEP_POLL` sets how often the
engine looks at a waiting step (a smoke run uses `1s`).

The console is at `/tenants`: the same actions as pages, signed in at the platform realm, with CSRF tokens, and the shown-once
secrets rendered in the answer to one POST and nowhere else.

## Identity per mode

| Mode | What the identity step makes | Token claims |
|---|---|---|
| `realm` | Realm `t-<slug>` (the prefix is `keycloak.realm-prefix`), made by the overlay with `TENANCY=tenant-realm` and `--create-realm`; the gateway client (one shared secret in every tenant realm) with redirect URIs `<origin>/login/oauth2/code/tenant-<slug>`, post-logout `<origin>/` and web origin `<origin>` for each host (a removed host's go with it), and the audit console's client when configured, with the redirect URI `<console base>/login/oauth2/code/tenant-<slug>` (a realm made before the overlay set it: run the overlay on it once, `platform/keycloak/README.md`, "Tenancy"). | `tenant_id=<slug>`, `tenant_mode=realm` |
| `organization` | An organization in the shared realm, alias = slug, with one unverified domain `<slug>.<organization-domain-suffix>`; the first admin is its member. | with scope `organization:<slug>`: `tenant_id`, `tenant_mode=organization`, `organization` |
| `api-client` | The client `api-<slug>` (client credentials only) in the tenant's realm, or in the shared realm without `realm`; its service account holds `api-client-roles`. | `tenant_id=<slug>`, `tenant_mode=api-client` |

The first admin gets the role `first-admin-role` and a temporary password the registry returns once. An existing user is
matched by e-mail (ignoring case), whatever its username: the first admin of two organizations under two usernames is one
user, and the password answer names the username that user signs in with. A user with the first admin's username and
another e-mail is another person, and `seed-admin` fails, so one tenant's admin never takes over another tenant's user.

The shared realm is the platform's realm, so it also holds the platform's own staff. The registry marks every user it
creates with the attribute `elioo-tenant-registry=created` (declared in the realm's User Profile, admins only, set at
creation and never on a user that existed), and:

- `seed-admin` refuses (the step fails; no role, no membership) to attach an existing user who holds the realm role
  `platform-admin` or `platform-auditor`;
- `delete-identity` deletes a former member only when it carries the mark and belongs to no other organization; a user
  that existed before is kept (`usersKept` in the step's detail);
- the first admin's password reset is 409 for a user without the mark: the registry hands out passwords only for
  accounts it made.

## The database bootstrap (I5) and roles

Plan 1's `bootstrap.sql` (`kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql`) is run once per context database by
a DBA. It makes `app_<service>`, `migrator_<service>`, `tenant_owner`, `ref_writer`, `ref_reader`, `tenant_platform` and the schemas `ref`,
`platform` and `no_tenant`. This service ships `docker/context-db-bootstrap.sql`, run after it in every context database, which
makes `tenant_provisioner`: `LOGIN CREATEROLE`, `CONNECT` and `CREATE` on the database, `tenant_owner` with `INHERIT TRUE, SET
TRUE`, and `ref_reader` and `tenant_platform` `WITH ADMIN TRUE, INHERIT FALSE, SET FALSE`. It is the same script in production
and locally, and it holds no password: the operator passes the value of the Secret `registry-tenant-provisioner-<alias>` as
`-v PROVISIONER_PASSWORD=…` (psql connected to that database), and a run without it stops before it changes anything. A role
belongs to the whole server, so in a second context database of the same server the script finds `tenant_provisioner`, leaves
its password as it is and adds only the grants on that database: every alias on one server holds the same password. The
registry's `database` step runs as
`tenant_provisioner`, with the statements of plan 1's `provision-tenant.sql`, and creates a schema `t_<slug>` owned by
`tenant_owner`, a read-write and a read-only role, and the grants to `app_<service>`.

The registry's own database has two logins (`compose/init-users.sql` locally): the owner, which only the migrate run mode holds
(Liquibase), and the runtime user, which reads and writes the registry's tables, and may only insert into and read the history.

## The export protocol (R4, R5)

Two topics: `platform.tenant-command.v1` (key slug; `commandId`, `tenantId`, `kind` `export` or `remove-audit`, `at`) and
`platform.tenant-command-result.v1` (key `<slug>:<service>`; `commandId`, `tenantId`, `kind`, `service`, `context`, `status`,
`location`, `sha256`, `bytes`, `error`, `at`). Only the registry writes the first; the Kafka ACL vouches for it. Each attempt of
a step sends a new `commandId`. Every service holding the tenant (its migrator in `watch` mode) and the audit service answer
`export`; the audit service alone answers `remove-audit`.

An answer is bound to its command. The registry keeps every command it sends (`registry.tenant_command`, written in the
transaction that puts the command in the outbox) and keeps an answer only when that command was sent about the answer's
`tenantId` and of its `kind`; an answer to a command it never sent, or one naming another tenant or kind, is refused (a WARN
with the command id, counted in `registry.results.invalid`). So an answer cannot settle another tenant's command or put a
location on another tenant's page.

The registry trusts a result's `service` (and `context`) field as written: it does not check who sent the message. What
vouches for it is the Kafka ACL on `platform.tenant-command-result.v1`, which lets only the services that hold tenants write
there (`platform/kafka/strimzi`). A principal with Write on that topic could answer for another service; grant it to
service users only, never to a person or a tool.

One system-wide destination, `s3://bucket/prefix` or `file:/dir` (`ELIOO_EXPORT_DESTINATION`; the audit service reads
`AUDIT_TENANT_EXPORT_DESTINATION`). An object is `<destination>/<slug>/<commandId>/<service>-<context>.zip` with a
`manifest.json` and one `<table>.csv` per tenant table; `ref` and `platform` rows are not exported. The console lists each
answer's location, size and sha256 for the person who hands it over. Removal is due at `offboardingStartedAt +
max(graceDays, dataRetentionDays)` days and never before the hand-over when `exportRequired`.

**The exported files expire.** The registry holds no writer credential for the destination and never deletes an export. The
bucket does it: an expiry lifecycle rule on `<destination>/` (every `<slug>/…` under it) deletes an object some time after
the hand-over (GO-LIVE, "The export bucket"; 30 days after the hand-over window is the suggested default, the operator's
choice). So the recipient must copy the files out when they are handed over; the console says so beside the list. A crash
or a retry can leave an extra object under another `commandId` of the same tenant (an attempt's answers that no longer
count); the same rule deletes it.

**What the listeners do with a record.** The migration reports and the command results are read one at a time, and a
record's offset is committed once its write has committed. A value that is no report or result, a report about a tenant the
registry does not know, and an answer its command does not admit (above) are logged (topic, partition, offset; never the
value) and skipped; the unreadable report is counted in `registry.reports.invalid`, every refused answer in
`registry.results.invalid`. A record whose write meets an unavailable database (a failover, a restart) is tried
again in place with no limit, the pauses starting at 1 s and doubling up to 60 s (`elioo.tenant-registry.listener-retry.*`),
so it is stored once the database is back; the records behind it on its partition wait. A record that fails for any other
reason is tried 3 times, 1 s apart, then logged at ERROR with its topic, partition, offset and key, counted in
`registry.listener.skipped` (tag `topic`), and skipped: the registry has no dead-letter topic.

## Configuration

Properties are `elioo.tenant-registry.*`; the deployment mounts them as a YAML file (`REGISTRY_CONFIG`, default
`/config/tenant-registry.yaml`, a ConfigMap, `k8s/configmap.yaml`). A secret never sits in the file: the file names an
environment variable with `${…}`. Environment variables:

| Variable | Meaning |
|---|---|
| `REGISTRY_CONFIG` | The config file's path. |
| `REGISTRY_DB_URL`, `REGISTRY_DB_USER`, `REGISTRY_DB_PASSWORD` | The registry's database, the runtime user. Required. |
| `REGISTRY_DB_MIGRATION_USER`, `REGISTRY_DB_MIGRATION_PASSWORD` | The owner, the migrate run mode only (`--elioo.tenant-registry.migrate`). Never in the Deployment. |
| `REGISTRY_<ALIAS>_DB_PASSWORD` | `tenant_provisioner`'s password in a context database (the name the config file gives; `REGISTRY_CLINIC_DB_PASSWORD` in the examples). |
| `REGISTRY_KEYCLOAK_ADMIN_PASSWORD` | The Keycloak admin account the registry signs in with. |
| `REGISTRY_GATEWAY_CLIENT_SECRET` | The one secret of the gateway client in every tenant realm. |
| `REGISTRY_AUDIT_CONSOLE_CLIENT_SECRET` | The one secret of the audit console's client in every tenant realm (optional). |
| `REGISTRY_FLAGS_TOKEN` | The flags server's tenant token (optional). |
| `REGISTRY_JWT_ISSUER_URI`, `REGISTRY_JWT_AUDIENCE` | The API's token issuer (the platform realm) and the audience tokens must carry; equal to the overlay's `SYSTEM_AUDIENCE`. Both required. |
| `REGISTRY_OIDC_ISSUER_URI`, `REGISTRY_CONSOLE_CLIENT_ID`, `REGISTRY_CONSOLE_CLIENT_SECRET` | The console's sign-in: the platform realm and the confidential client the overlay makes from `REGISTRY_CONSOLE_CLIENT_ID` and `REGISTRY_CONSOLE_BASE_URL`. The client lists `{baseUrl}/login/oauth2/code/keycloak` and the post-logout redirect `{baseUrl}/tenants`, and its ID token carries `realm_access.roles` (the overlay's mapper). |
| `REGISTRY_COOKIE_SECURE` | `true` by default; `false` for plain HTTP locally. |
| `REGISTRY_SESSION_IDLE` | The console session's idle time, `30m`. |
| `REGISTRY_STEP_POLL` | The engine's look at a waiting step, `5s`. |
| `MESSAGING_ENABLED`, `KAFKA_BOOTSTRAP_SERVERS`, `SPRING_KAFKA_*` | Kafka. Off, nothing is sent or read; the outbox still fills. |
| `MESSAGING_RELAY_*` | The outbox relay (`ENABLED`, `INTERVAL`, `BATCH_SIZE`, `RETENTION`, `HOUSEKEEPING_INTERVAL`). |
| `KCADM` | The `kcadm.sh` the overlay runs (the image sets it). |
| `DB_POOL_MAX_SIZE`, `DB_POOL_CONNECTION_TIMEOUT`, `SHUTDOWN_PHASE_TIMEOUT`, `APP_LOG_LEVEL`, `TRACING_SAMPLING`, `OTEL_EXPORTER_OTLP_ENDPOINT`, `SERVICE_VERSION`, `DEPLOYMENT_ENVIRONMENT`, `SERVER_PORT` | The platform services' usual ones. |

The file's settings:

| Property | Meaning |
|---|---|
| `base-domain` | The domain whose subdomains are the tenants' hosts. The registry does not start unless `<slug>.<base-domain>` is a host name (at most 221 characters, lower-cased). |
| `databases.<alias>.url`, `.username`, `.password` | One context database, as `tenant_provisioner`. Its pool (2 connections) bounds every wait: a 60 s socket timeout, TCP keepalive, and a 30 s `lock_timeout` on the server, so a database that stops answering fails the step (retry it) instead of holding the engine. |
| `contexts.<context>.default-database`, `.services` | The database a tenant's schema goes to by default, and the services that report on it. A context name is at most 25 characters. |
| `keycloak.url`, `.admin-realm`, `.admin-user`, `.admin-password` | The identity provider (a trailing `/` is dropped) and the account that creates realms (`create-realm`) and is `realm-admin` of the shared realm. A call answered 401 signs in again once. |
| `keycloak.shared-realm`, `.realm-prefix`, `.organization-domain-suffix` | The shared realm; the tenant realms' prefix; an organization's domain suffix. All three required, no default (the examples use `t-` and `tenants.internal`). |
| `keycloak.overlay-env`, `.overlay-dir`, `.kcadm` | The system's overlay values file; the folder of `apply-overlay.sh` (the image: `/opt/overlay`); `kcadm.sh`. |
| `keycloak.gateway-client-secret`, `.audit-console-client-secret` | The shared secrets above. |
| `keycloak.first-admin-role`, `.api-client-roles`, `.gateway-origin` | The first admin's role; the API client's roles; a host's origin, `https://{host}`: a scheme, `{host}` and maybe a port, no path (the registry does not start otherwise). |
| `flags.url`, `.token`, `.defaults` | The flags server (blank turns seeding off) and each feature's starting value. |
| `audit.enabled` | Whether the audit service holds tenant streams. |
| `default-requests-per-second` (50), `migration-timeout` (15m), `export-timeout` (6h), `step-poll` (5s) | The engine's timings. |

## Running it locally

```sh
bash scripts/build-tenant-registry.sh --image                    # elioo-tenant-registry:local (or --image my/tag:1)
bash scripts/build-tenant-registry.sh --up                       # the whole smoke, in compose project elioo-tenant-registry-smoke
```

`--image [TAG]` builds the image alone (the service, the overlay, `kcadm.sh` and `jq`); plan 3's smoke builds its registry
image that way. `--up` builds the image under a smoke tag, runs `tests/tenant-registry/up.sh` and removes the stack with its
volumes. The smoke makes the shared realm `demo` through the overlay (`TENANCY=shared-realm` and `REGISTRY_CONSOLE_*`, which
also make the role `platform-admin`), signs a `platform-admin` in, and then: creates `smoke-a`, waits for `migrate`, reports
a migration from `appointment/clinic` on `platform.tenant-migration.v1`, issues a credential and reads its token's
`tenant_id`, suspends, checks `platform.tenant.v1`'s last record, then offboards with `exportRequired=false` and
`graceDays=0` and checks the schema and the realm are gone.

To run the stack by hand, use the copy in `build/tenant-registry/` (the build script puts into its `compose/` what `compose.yml`
mounts: plan 1's `bootstrap.sql` rendered for `appointment`, the four `platform.tenant*` topic definitions and the topic
scripts): `KEYCLOAK_PORT=8080 docker compose up -d registry`, then make the realm `demo` and run the overlay as the smoke does,
with `REGISTRY_CONSOLE_BASE_URL=http://localhost:8086` in its file. The overlay makes the console client's secret and does not
print it: read it (`kcadm get clients/<id>/client-secret`) and recreate the registry with it,
`KEYCLOAK_PORT=8080 REGISTRY_CONSOLE_CLIENT_SECRET=<it> docker compose up -d registry`; compose's default value is not
Keycloak's, so the console sign-in fails without it. The browser must reach Keycloak at `http://keycloak:8080` (add
`127.0.0.1 keycloak` to `/etc/hosts`; `KEYCLOAK_PORT` publishes it on 18081 otherwise), because Keycloak's hostname is fixed so
every token's issuer is the one the registry verifies.

## What the registry never stores

- A tenant's credential: issuing one rotates it in Keycloak and returns it once. The first admin's temporary password is the same.
- A password, a client secret or an admin token in a log line, a history row, an exception message, a step error, a Kafka
  message or the overlay env file it renders (the admin account travels in the overlay's process environment, never in the file).
- A tenant's own data: the registry holds the record, the steps, the history and the reports; the data is in the services'
  databases and, at the end, in the export.
- The owner's database credentials: only the migrate run mode reads them.
