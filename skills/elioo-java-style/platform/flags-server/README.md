# Flags server

The feature-flag server for the platform: [ff4j](https://ff4j.github.io/) 3.0.0 core with
Spring-JDBC stores on Postgres, ff4j's own web console, and a small API its clients use. Services
read their flags and switches from it and register the route flags and switches they declare; people
(support and developers, with the same rights) change them in the console, and every change is
written to an audit trail in the same transaction. It is a servlet-stack Spring Boot 4.1.3 service
(Java 25, virtual threads, Liquibase), built from the servlet kit.

## Two differences from a business service

1. **Security is its own** (design §6), not the kit's JWT modes (`standard`, `strict`,
   `trust-gateway`): its callers are people with local accounts and services with static tokens.
2. **No slices.** It has no domain of its own. Its parts are `config/`, `console/` (ff4j's servlet
   and our pages), `api/` (read and registration endpoints), `tenant/` (the tenant overrides API and
   the tenant switches page), `audit/`, `account/` and `store/` (the ff4j stores and their audit
   decorators), next to the kit's `core/`. It does not read flags
   itself: the kit's `core/flags` is not copied.

## Paths

| Path | Who | How |
|---|---|---|
| `GET /ff4j/store/groups/{group}` | a service | `Authorization: Bearer <read token>`; a group's flags in ff4j's `FeatureApiBean` shape; an unknown or empty group is 404 |
| `GET /ff4j/propertyStore/properties?service=<name>` | a service | read token; the service's switches and its features' tenant overrides, in `PropertyApiBean` shape (what the kit asks for); without `service`, or with a blank one, every property |
| `POST /flags/registrations` | a service | `Authorization: Bearer <register token>`; body at most 256 KB; answers 200 `{"created":n,"released":n,"unchanged":n}` |
| `GET`, `PUT /flags/tenants/{slug}/overrides`, `DELETE /flags/tenants/{slug}` | the tenant registry | `Authorization: Bearer <tenant token>`; a tenant's route overrides (see Per-tenant switches) |
| `/ff4j-console/**` | a person | ff4j's console, signed in, same-origin only: a change (an `op` parameter, or any method but GET) is refused unless `Sec-Fetch-Site` is `same-origin` or `none` (when the browser sends it) and the `Origin`, else `Referer`, it names is this server |
| `/login`, `/account/password` | a person | form sign-in; change your own password |
| `/admin/users` | a person | accounts: create, disable, enable, reset a password |
| `/flags/stale` | a person | flags no service has registered for `FLAGS_STALE_AFTER` |
| `/flags/tenant-switches` | a person | one tenant's route switches (see Per-tenant switches) |
| `/audit` | a person | the audit trail, filtered by target, actor and date |
| `/actuator/health` | the platform | the only actuator endpoint; includes the database |

Any other path under `/ff4j/**` is 404, and no write method exists there. A wrong or missing token
answers 401 `AUTH_REQUIRED`; an anonymous browser request is redirected to `/login`.

## Environment variables

| Variable | Default | Meaning |
|---|---|---|
| `FLAGS_DB_URL` | none (required) | JDBC URL of the `flags` database |
| `FLAGS_DB_USER` | none (required) | the runtime user the application signs in as |
| `FLAGS_DB_PASSWORD` | none (required) | its password |
| `FLAGS_DB_MIGRATION_USER` | none (required) | the owner Liquibase signs in as |
| `FLAGS_DB_MIGRATION_PASSWORD` | none (required) | its password |
| `FLAGS_READ_TOKENS` | none (required) | one or two read tokens, comma-separated, each at least 32 characters |
| `FLAGS_REGISTER_TOKENS` | none (required) | one or two register tokens, same rules; never a read token |
| `FLAGS_TENANT_TOKENS` | empty | none, one or two tenant tokens, same rules; never a read or register token. With none, `/flags/tenants/**` answers 401 to everyone |
| `FLAGS_BOOTSTRAP_ADMIN_USERNAME` | empty | the first account, created on first start only when no account exists |
| `FLAGS_BOOTSTRAP_ADMIN_PASSWORD` | empty | its temporary password: at least 12 characters, at most 72 bytes, not the username |
| `FLAGS_COOKIE_SECURE` | `true` | the session cookie is HTTPS-only; `false` only for a local run over plain HTTP |
| `FLAGS_STALE_AFTER` | `30d` | how long a flag may go unregistered before `/flags/stale` lists it |
| `FLAGS_SESSION_IDLE` | `30m` | the console session's idle timeout |

The server refuses to start without both token lists or with a token shorter than 32 characters.
Also read, all optional: `SERVER_PORT` (`8080`), `APP_LOG_LEVEL` (`INFO`), `TRACING_SAMPLING`
(`1.0`), `OTEL_EXPORTER_OTLP_ENDPOINT` (`http://localhost:4318`: traces and metrics over OTLP, as the kit, P43),
`SERVICE_VERSION` and `DEPLOYMENT_ENVIRONMENT` (`unknown`). Logs go to stdout as JSON, one object per line; the `local` profile prints coloured text.

## Database users

Two users, so the application can never change its own schema or its audit trail:

- the **owner** (`FLAGS_DB_MIGRATION_USER`) owns the database and the `flags` schema; Liquibase runs
  as it and creates every table;
- the **runtime user** (`FLAGS_DB_USER`) gets, from Liquibase's own changesets, read and write on the
  ff4j tables, no `DELETE` on the account and registration tables, and only `INSERT, SELECT` on
  `audit_event`. The changesets quote its name, so it is taken exactly as written (a hyphen or
  capitals included).

Provision them once, as a database administrator (replace the passwords):

```sql
CREATE ROLE flags_owner LOGIN PASSWORD '<owner password>';
CREATE ROLE flags_app LOGIN PASSWORD '<runtime password>';
CREATE DATABASE flags OWNER flags_owner;
GRANT CONNECT ON DATABASE flags TO flags_app;
```

`docker/init-db.sql` does the runtime role for the local compose stack.

## Run it locally

This directory carries no Gradle wrapper (`gradlew` and its jar). In the skill repository,
`scripts/build-flags-server.sh` copies the server to `build/flags-server/` and generates the wrapper
there; run it from that copy:

```
bash scripts/build-flags-server.sh --image   # in the skill repository: the copy, its wrapper, and the image elioo-flags-server:local
cd build/flags-server
docker compose up -d                         # the database only (port 55436, FLAGS_DB_PORT)
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun
docker compose --profile app up -d           # the whole stack (port 58086, FLAGS_APP_PORT), on that image
```

The `local` profile (`application-local.properties`) fills in the compose database, local tokens
and a bootstrap admin only where the environment gives none. `bash scripts/build-flags-server.sh
--up` in the skill repository builds the image and runs the smoke test against the compose stack.

## First sign-in

On first start, with no account in the database, the server creates the bootstrap admin from
`FLAGS_BOOTSTRAP_ADMIN_USERNAME` and `FLAGS_BOOTSTRAP_ADMIN_PASSWORD`. Sign in at `/login`: the
password is temporary, so you are sent to `/account/password` and must choose your own (at least 12
characters, at most 72 bytes, not your account name) before anything else. Then create one named
account per person at `/admin/users` (each gets a temporary password to change at first sign-in),
and remove the bootstrap variables from the environment. Five failed sign-ins lock an account for
15 minutes. An account is disabled, never deleted, and the last enabled account cannot be disabled.
A password change, a reset or a disable signs the account out everywhere else: each of its other
sessions goes to `/login` at its next request (enabling the account again does not bring them back);
the session that changed its own password stays signed in.

## Rotating a token

Each list holds one or two tokens, so a rotation never stops a service:

1. Add the new value to the list (`FLAGS_READ_TOKENS=<old>,<new>`) and restart the server.
2. Move the services to the new value, one at a time.
3. Remove the old value from the list and restart.

Do the same for `FLAGS_REGISTER_TOKENS`, and for `FLAGS_TENANT_TOKENS` (its other end is the tenant
registry's `REGISTRY_FLAGS_TOKEN`). Tokens are never logged and never appear in the audit trail.

## What not to expose

The server is for the **internal network only** and is **never routed by the gateway**. `/ff4j/**`,
`/flags/registrations` and `/ff4j-console/**` must never be public: services reach them directly,
by name, with their token; people reach the console through the internal network or a VPN. Serve
the console over HTTPS (keep `FLAGS_COOKIE_SECURE` at `true`); behind a TLS-terminating proxy,
`server.forward-headers-strategy=framework` keeps the scheme and host the browser used.

## The console's tabs

The console is for support to switch flags and switches on and off: support has the same rights as
developers, each person signs in with a local account, and the console is reached on the internal
network only. Bringing in a feature file is not a console job but a deploy-time one, and nothing here
reads a file: each service creates its own route flags and switches when it starts, by registration
(`POST /flags/registrations` with the register token, GUIDE §15; create-only, sent again every
service's `FLAGS_REGISTRATION_INTERVAL`), and a new tenant's overrides come from the tenant registry's `seed-flags`
step. A flag is then changed by a person in the console, or by the tenant registry through the API.

ff4j's console is used as shipped, except two of its pages. Its navigation fragment
(`views/view-navbar.html`): the donation form, external images and language menu are removed, links to
this server's own pages are added, and the one tab that cannot work here is unlinked from the navigation
bar: **About** (`infos`), which links to and loads images from other sites, while the console may
reference only this server (its link stays only in the back bar of ff4j's About page itself). Its home
page (`views/view-home.html`): the **Import** shortcut and its dialog are removed. ff4j's import posts a
multipart form, and its servlet is registered without a multipart config, so it never imported (and
an import through ff4j's console would write each item in its own transaction, and could turn on ff4j's
autocreate and event audit); a hand-made POST of one still imports nothing. Export stays. The monitoring
tabs (feature usage, time series, ff4j's audit) read ff4j's in-memory event repository, which stays
empty because ff4j's event audit is off; the audit trail is `/audit`.

## Per-tenant switches

A tenant can have a route switched off while it stays on for everyone else. The override is an ff4j
property named `tenant.<slug>.<route flag>` with the value `true` or `false` and the fixed values
`false` and `true`; the kit's flags client reads it from the property feed. The slug is
`[a-z][a-z0-9-]{1,30}`. The tenant registry writes it through the API with the tenant token:

- `GET /flags/tenants/{slug}/overrides` answers `{"route.GET./x": false}`;
- `PUT /flags/tenants/{slug}/overrides` with `{"overrides":{"route.GET./x":false}}` sets them all or
  none, and answers `{"set":n,"unchanged":n}`; an unknown route, a bad slug or a property name over
  100 characters is 400 `FIELD_INVALID`;
- `DELETE /flags/tenants/{slug}` removes every override of the tenant and answers `{"removed":n}`;
  removing again answers `{"removed":0}`.

A person reaches the same switches at `/flags/tenant-switches?tenant=<slug>`: every route flag with its
global value and the tenant's override, and a button each for off, on and the global value. Both ways
write through the audited property store: the API as the actor `tenant-registry`, the page as the
signed-in user. No service may register under the name `tenant` (400, `service: reserved`), and the
stale page leaves the overrides out: no service registers them.

## The audit trail

Every change to a flag, a property, a group or an account, and every sign-in event, writes one row
to `audit_event` in the same transaction: who (a person, a registration or the system), what, the
target, the state before and after, and the trace id. No code path updates or deletes a row, and the
runtime user cannot. **Rows are kept until a person with database access archives them**: copy the
old rows out as the owner, then delete them; the application never does.

## One replica

Run exactly one replica. Sessions live in memory, so a restart signs everyone out, and the ff4j
stores are read straight from the database on every request (no cache), so a second replica would
only split the sessions.
