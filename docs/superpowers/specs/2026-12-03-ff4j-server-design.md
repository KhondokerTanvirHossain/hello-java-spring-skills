# The flags server (ff4j) — design

Status: approved by Tanvir, 2026-12-03 (build after all four platform designs are confirmed)
Part of: platform pieces the skill provides — flags server, auth server, gateway, event messaging
(designed in that order; built after all four designs are confirmed).
Depends on: the feature-flags client (P41, guide §15, merged 2026-12-03).

## 1. Intent

Every service already reads its flags from "a central ff4j server" (§15): a background refresher
fetches the service's group and the shared properties over REST, and every check is answered by an
in-memory ff4j inside the service. Nothing provides that server yet. This design is that server:
the one place where developers **and the support team** see every API of every service and switch
it off during an incident, release an unreleased API, change a runtime switch (refund vs no
refund), or narrow a feature with ff4j's rules.

Why now: without it, the client has nothing to talk to; and the support team must be able to act at
2 am without a developer or a deploy.

What success looks like: a support person signs in, finds the cancellation API of the appointment
service in a list grouped by service, switches it off, and within one refresh interval (10 s by
default) the service answers 503 `FEATURE_DISABLED`; the audit page shows who did it, when, and the
value before and after.

## 2. Goals, non-goals, anti-goals

Goals
- A web console for developers and support with **the same full rights** (Tanvir, 2026-12-03).
- **Every API of every service is listed without anyone creating it by hand**: services register
  their flags at startup, create-only (Tanvir, 2026-12-03).
- An audit trail of every change and every sign-in, readable in the console, editable by nobody.
- The read contract the client already speaks, unchanged.
- **Least change**: ff4j's own console, wrapped (Tanvir, 2026-12-03).

Non-goals (now)
- Single sign-on or an identity provider. Accounts live on this server (Tanvir); Spring Security
  makes a later swap a configuration change.
- A second sign-in factor. The console is reachable only on the internal network (Tanvir).
- Per-service or per-team rights for console users. One role, full rights (Tanvir).
- More than one replica. One instance per environment; Kubernetes restarts it. Services keep their
  last snapshot while it is away (§15), so an outage changes nothing until someone needs to switch.
- Pushing changes to services. They poll (§15); nothing changes there.
- Evaluating flags on the server. The server stores; services evaluate.
- Approvals or four-eyes changes.

Anti-goals (a failure even if it works)
- A service can change a flag a person set. Registration only creates what is missing.
- The console or any write path is reachable from outside the internal network or routed by the
  gateway.
- Shared accounts. One named account per person, or the audit trail lies.
- Anything can edit or delete an audit row.
- A destructive ff4j endpoint (`clear`, `createSchema`) is reachable at all.

## 3. Decided with Tanvir (2026-12-03)

| Question | Decision |
|---|---|
| Who uses the console | developers and the support team |
| Rights | support = developers, one full-rights role |
| Sign-in | accounts kept on this server (simplest), with the guards in §6 |
| Exposure | internal network only, so password only |
| Environments | one server per environment (dev, staging, prod) |
| How flags appear | services register them at startup, create-only |
| Console | A: ff4j's own console, wrapped (least change) |

## 4. Approaches considered

- **A. ff4j's console (`ff4j-web` 3.0.0), wrapped — chosen.** We add sign-in, audit, registration
  and the read API around it; ff4j's pages do the flag editing. Least code. Cost: its look is
  ff4j's 2015-era Bootstrap UI, and its toggles are GET links (§6.4).
- B. Our own console over ff4j core. Fully ours (grouping, stale markers, before/after inline), no
  version risk; several times the code, every strategy editor rebuilt by hand.
- C. API only plus a tiny on/off page. Out: support edits properties and strategies too.

**The spike (2026-12-03, Boot 4.1.3, Tomcat 11, Java 25) proved A**: `ff4j-web` 3.0.0 starts with no
exclusions or pins, runs behind form login, lists features, toggles features and groups, edits
properties, and serves all 26 of its CSS/JS/image files locally. It also showed that ff4j's REST
module (`ff4j-webapi`) is JAX-RS: it needs Jersey plus four fragile pieces of glue, drags javax-era
Swagger 1 libraries, answers errors as text, and lets a read-only caller `POST /ff4j/store/clear`
(wipe every flag; verified). **So this server does not mount `ff4j-webapi`.** The two reads the
client makes and the registration call are three small Spring MVC endpoints of our own (§5.2,
§5.3); there is nothing destructive to lock down because it does not exist.

## 5. The design

### 5.1 Shape

A servlet-stack service (§2 servlet build, Java 25, Boot 4.1.3, virtual threads, Spring JDBC,
HikariCP, Liquibase, Postgres), built from the servlet kit: logging, error envelope, actuator,
Dockerfile, compose. Two deliberate differences from a business service, both stated in its README:
- **Security** is this server's own (§6), not the kit's JWT modes (`standard`/`strict`/
  `trust-gateway`): its callers are people with local accounts and services with static tokens.
- **No slices.** It has no domain of its own; its parts are `console/` (ff4j servlet and our pages),
  `api/` (read and registration endpoints), `audit/`, `account/`, `store/` (ff4j stores and their
  audit decorators). It does not read flags itself (the kit's `core/flags` is off).

```
                       internal network only
   people ──(browser)──> /login, /ff4j-console/**, /flags/**, /admin/**   form login, session
   services ──(token)──> GET  /ff4j/store/groups/{group}                  read token
                         GET  /ff4j/propertyStore/properties               read token
                         POST /flags/registrations                         register token
                                        │
                          ff4j (core 3.0.0) with Spring-JDBC stores ──> Postgres
                          wrapped by audit decorators ─────────────────> audit_event
```

### 5.2 Read API (the client's contract, unchanged)

- `GET /ff4j/store/groups/{group}` → 200, a JSON array of the group's features in ff4j's
  `FeatureApiBean` shape (`uid`, `enable`, `description`, `group`, `permissions`,
  `flippingStrategy`, `customProperties`), exactly as the spike recorded it; a group with no
  features or an unknown group → 404 (the client reads 404 as "no feature left").
- `GET /ff4j/propertyStore/properties` → 200, a JSON array in ff4j's `PropertyApiBean` shape
  (`name`, `type`, `value`, `fixedValues`).
- A **contract test** feeds both answers, produced by this server from a seeded store, into the
  kit's `FlagDocument.parse` and asserts the parsed snapshot. If either side drifts, a build fails.
- Any other path under `/ff4j/**` is 404. No write method exists under `/ff4j/**`.
- Errors use the kit's JSON envelope.

### 5.3 Registration (create-only)

`POST /flags/registrations`, register token, body (bounded, 256 KB):

```json
{ "service": "appointments",
  "routes":   [ { "flag": "route.POST./api/v1/appointments/{}/cancel", "released": true },
                { "flag": "route.GET./api/v1/appointments/export",      "released": false } ],
  "switches": [ { "name": "appointments.appointment.cancellation",
                  "variants": ["refund", "no-refund"], "default": "refund" } ] }
```

Rules, in one transaction per request:
1. **A missing route flag is created** in group `service`: released → `enable=true`, unreleased →
   `enable=false`. This matches what the gate already does without a flag (§15), so registering
   changes no behaviour.
2. **A missing switch is created** as an ff4j string property `name`, value `default`,
   `fixedValues` = `variants` (the console shows them as a choice).
3. **An existing flag or switch is never changed**, with two exceptions that change no behaviour a
   person chose:
   - a switch gains a variant the service added to `fixedValues` (its value is untouched);
   - **release**: a route registered `released: true` whose flag was created by registration as
     unreleased (off) and **never changed by a person** (no USER row in its audit) is switched on.
     Without this, removing `@Unreleased` before anyone switched the flag on would make the newly
     released API answer 503 on deploy. If a person ever touched it, it is left as it is and the
     stale page (§5.5) lists it under "released route switched off".
4. Every registered flag and switch gets `last_registered_at = now` (table `flag_registration`:
   `uid`, `kind` ROUTE|SWITCH, `service`, `released`, `first_registered_at`, `last_registered_at`).
5. Everything created or released is written to the audit trail with actor type `REGISTRATION`
   and the service name.
6. The answer: 200 `{ "created": n, "released": n, "unchanged": n }`. A `service` that is not a
   valid group name, a flag that does not start with `route.`, or a switch whose name does not start
   with `<service>.` → 400 with the envelope; nothing is written.

Flags are uniquely named across services already: a route flag holds the service's path segment and
a switch holds the service prefix (§15).

### 5.4 Client change (both stacks, kit `core/flags`)

- New property `elioo.flags.server.register-token` (`FLAGS_SERVER_REGISTER_TOKEN`, none). Absent →
  no registration, one INFO line.
- After the context has started, and again every `elioo.flags.registration-interval`
  (`FLAGS_REGISTRATION_INTERVAL`, 24 h) while it runs, the refresher's own thread sends a
  registration built from
  `FeatureGateMapping` (every mapped route: flag and whether it is `@Unreleased`; reactive functional
  routes included) and `FeatureSwitches` (every switch chosen: name, variant keys, default).
- Failure (server down, non-2xx, timeout) → one WARN with the status only, and it tries again on the
  next refresh until it succeeds. It never blocks startup, a request, or the flag fetch.
- Re-registering daily keeps `last_registered_at` fresh for a service that runs for weeks without a
  restart, so the stale list (§5.5) never shows a healthy service; the release rule runs on every
  registration.
- Tests per stack: WireMock asserts the body; a failed registration is retried; nothing is sent
  without the token.

### 5.5 Stale and odd flags

A read-only page `/flags/stale` (console users) with three lists, each linking to the console:
- **Not registered for `flags.stale-after` (30 days)**: probably a route or switch that was
  removed from the code. Deleting stays a person's act in the console.
- **Never registered**: created by hand (a typo, or a flag for a service not deployed yet).
- **Released route switched off**: a route registered `released` whose flag is off — usually an
  incident switch someone forgot to turn back on.

### 5.5a Group switches never release unfinished APIs

ff4j's console can enable or disable a whole group (a service) at once. Disabling a group is a
useful incident switch; enabling it again must not switch on the off flags of `@Unreleased` routes.
The feature-store decorator (§5.7) therefore carries out a group enable or disable **feature by
feature**, writing one audit row per feature, and **a group enable skips every route flag whose
latest registration says `released: false`**: those stay off. Releasing an unfinished API is always
a single, deliberate switch on that one flag.

### 5.5b A route flag lives as long as its route

Registration creates a flag for every mapped route, so a route always has one while it exists. This
changes §15's lifecycle, and the guide's text changes with it:
- **To release** an `@Unreleased` API: switch its flag on in the console (or narrow it with a rule
  first); remove `@Unreleased` in the next release. The flag stays; it is now the route's incident
  switch.
- **Deleting** a flag is only for routes and switches that no longer exist (the stale list). A flag
  deleted while its route still exists is created again, released routes on and unreleased ones off,
  at the service's next registration; that is the intended state, not a bug.

### 5.6 Store

- ff4j's Spring-JDBC stores (`org.ff4j:ff4j-store-springjdbc:3.0.0`: `FeatureStoreSpringJdbc`,
  `PropertyStoreSpringJdbc`), so a store write and its audit row share one Spring transaction.
  (The spike inspected this artifact but did not compile it; the first plan task proves it. If it
  fails on Spring 7, the fallback is ff4j-core's `JdbcFeatureStore`/`JdbcPropertyStore` on a
  `TransactionAwareDataSourceProxy`.)
- ff4j's own audit of flag checks (`EventRepository`) is off: the server never evaluates flags, and
  it would write a row per check.
- **Liquibase owns the schema** (§10): a changeset per ff4j table (`FF4J_FEATURES`, `FF4J_ROLES`,
  `FF4J_CUSTOM_PROPERTIES`, `FF4J_PROPERTIES`) copied from ff4j's generic `schema-ddl.sql`, which
  uses only types Postgres accepts; `createSchema()` is never called. `FF4J_AUDIT` is not created.
  Our tables: `console_user`, `audit_event`, `flag_registration`.
- **Two database users.** Liquibase runs as the schema owner (`spring.liquibase.user`/`password`
  from `FLAGS_DB_MIGRATION_USER`/`_PASSWORD`); the application runs as a separate runtime user
  (`FLAGS_DB_USER`/`_PASSWORD`) with read and write rights on the ff4j and account tables and only
  `INSERT, SELECT` on `audit_event`, granted by the changesets. Compose creates both users with an
  init script; elsewhere whoever provisions the database creates them (the README gives the SQL).
  Without the split, the grant on `audit_event` would mean nothing, because the owner can always
  update its own table.
- No cache: each read is a few small queries. N services polling every 10 s is light, and the
  console always shows the truth.

### 5.7 Audit trail

- Decorators `AuditedFeatureStore` and `AuditedPropertyStore` wrap the stores; ff4j and the console
  only ever see the decorators. Every mutating call (create, update, delete, enable, disable,
  grant/remove role, group toggle, property value change) writes one `audit_event` row **in the
  same transaction** as the change: `id`, `at`, `actor`, `actor_type` USER|REGISTRATION|SYSTEM,
  `action`, `target_type` FEATURE|PROPERTY|GROUP|ACCOUNT|SIGN_IN, `target`, `before` (JSON),
  `after` (JSON), `trace_id`.
- The actor is the signed-in user (from the security context) or `registration:<service>`.
- Sign-ins (success, failure, lockout), sign-outs and account changes go to the same table.
- `/audit` (console users) lists events newest first, filtered by target, actor and date. There is
  no update or delete path in code; the application's database user has `INSERT, SELECT` only on
  `audit_event` (granted by the Liquibase changeset), so not even a bug can rewrite it.
- Retention: kept until a person with database access archives it; no automatic delete.

### 5.8 Operations

- Configuration from the environment: `FLAGS_DB_URL`/`_USER`/`_PASSWORD`, `FLAGS_READ_TOKENS`,
  `FLAGS_REGISTER_TOKENS` (each one or two values, comma-separated, so a token can rotate: add the
  new one, move services, remove the old), `FLAGS_BOOTSTRAP_ADMIN_USERNAME`/`_PASSWORD`,
  `FLAGS_COOKIE_SECURE` (default true), `FLAGS_STALE_AFTER` (30d), `FLAGS_SESSION_IDLE` (30m).
- Health at `/actuator/health` (database included); never routed by the gateway.
- One replica per environment; sessions in memory, so a restart signs people out.
- `server.forward-headers-strategy=framework` so redirects are right behind TLS termination.
- Logs per §7 (JSON, `traceId` on every line). A console user's name appears as `consoleUser` on
  its request's log lines and as `actor` in audit rows; `userId` stays reserved for patients'
  and staff's opaque token subjects in business services.

## 6. Security

### 6.1 Three filter chains

| Order | Paths | Who | How |
|---|---|---|---|
| 1 | `GET /ff4j/store/groups/*`, `GET /ff4j/propertyStore/properties` | services | `Authorization: Bearer <read token>`; everything else under `/ff4j/**` denied |
| 2 | `POST /flags/registrations` | services | `Authorization: Bearer <register token>` |
| 3 | everything else | people | form login, session; anonymous → `/login` |

Tokens are compared in constant time against configured values; a request never logs a token.
Actuator health is open on the internal network as in every kit service.

### 6.2 Accounts (local, Tanvir's choice)
- **No sign-up.** On first start, if no user exists, the bootstrap admin is created from the
  environment and must change its password at first sign-in.
- Every person gets a **named account**; a console user creates it with a temporary password that
  must be changed at first sign-in. One role: every console user can manage flags **and** accounts.
- Passwords: bcrypt (cost 12), at least 12 characters, not equal to the username.
- **Lockout**: 5 failed sign-ins → locked 15 minutes; every failure and lockout is audited.
- **Disable, never delete**: a disabled account cannot sign in; its audit history stays.
- Sessions: idle timeout 30 minutes; sign-out ends the session.
- Pages of our own (server-rendered Thymeleaf, already on the classpath): `/login`,
  `/account/password`, `/admin/users` (list, create, disable, enable, reset password).

### 6.3 Cookies and headers
Session cookie `HttpOnly`, `Secure` (configurable for local), `SameSite=Strict`. Security headers
(frame denial, no sniffing, a strict content security policy that allows ff4j's local assets).

### 6.4 The console's GET toggles and CSRF
ff4j's console switches flags with GET links (`?op=disable&uid=…`) and posts forms without CSRF
tokens, so Spring's CSRF tokens cannot protect it (with them on, its forms answer 403). For
`/ff4j-console/**` only:
- CSRF tokens are off;
- `SameSite=Strict` means a link or form on another site never carries the session;
- an **origin check** filter rejects (403) any request with `op=` or a non-GET method whose
  `Origin` (or, absent that, `Referer`) is present and not this server.
Our own pages keep Spring's normal CSRF tokens. With the console on the internal network only, this
is the accepted trade-off (Tanvir: least change).

## 7. Delivery and proof

- Lives in the skill: `skills/elioo-java-style/platform/flags-server/`, a complete service the skill
  copies into a platform repository when asked to set up the flags server, with its own README
  (environment variables, first sign-in, token rotation, what not to expose).
- Guide §15 gains "The flags server": what it is, the read and registration contract, how to deploy
  it, and that it is never routed by the gateway. SKILL.md names the trigger.
- A proposal entry P47 (accepted on approval of this design).
- Tests (§11 style): unit tests for registration rules (create, never change, release rule, fixed
  values, bad input); integration tests on Testcontainers Postgres for the read contract (with the
  kit's `FlagDocument.parse`), the three security chains (wrong token, wrong method, anonymous
  console, lockout), the audit decorators (a console toggle writes before/after with the user), the
  audit table's grants (an UPDATE is refused), and the origin check.
- The first plan task opens every page and tab of ff4j's console with ff4j's own event audit off
  and no Jersey on the classpath. A tab that fails (the home statistics, audit or usage tabs read
  ff4j's event repository) loses its navigation link by overriding only ff4j's navigation fragment;
  ff4j's pages are otherwise untouched.
- `scripts/build-flags-server.sh` builds and tests it; `--up` starts it with Postgres in compose,
  signs in with the bootstrap admin over HTTP, registers a fake service, toggles its flag through
  the console's own request, and reads it back through the read API.
- **The demos use it**: `demo/` and `demo-servlet/` compose files gain the flags server; both demos
  run with `FLAGS_ENABLED=true`, register on startup, and a smoke step switches one route off and
  sees 503 `FEATURE_DISABLED`, then back on.

## 8. Failure modes

| What | Effect |
|---|---|
| Flags server down | services keep their last snapshot (§15); registration retries; nobody can switch until it is back |
| Postgres down | console and reads fail (503 envelope); services keep their snapshot |
| A bad console change | visible in `/audit` with before/after; undone by a person |
| A service registers a wrong flag name | 400, nothing written; or it appears under "never registered" when made by hand |
| A token leaks | read token: an attacker reads flag names and rules (no patient data); register token: can only create missing flags. Rotate via the two-value lists |

## 9. Left to the builder

- Exact Thymeleaf layout of our pages (plain, matching ff4j's look is enough).
- How the decorators detect "changed by a person" for the release rule (a query on `audit_event`
  for the uid with `actor_type = USER` is enough).
- Whether `FeatureApiBean`/`PropertyApiBean` are reused from ff4j or mirrored as records; the
  contract test decides correctness either way. Reusing them must not pull `ff4j-webapi`'s Jersey or
  Swagger dependencies onto the classpath.

## 10. My calls in this document (for Tanvir to check)

1. Not mounting `ff4j-webapi`; three endpoints of our own instead (§4).
2. The release rule in §5.3 (3): registration switches on a released route's flag only if no person
   ever touched it.
3. Every console user can also manage accounts (one role, §6.2).
4. One replica, sessions in memory (§2).
5. Two static tokens per environment (read, register), rotatable, rather than tokens from the auth
   server (which is designed next and may replace them).
6. Audit rows protected by database grants, kept forever by default (§5.7).
7. The server lives inside the skill under `platform/`, and the demos run against it (§7).
8. Services re-register every 24 h as well as at startup, so long-running services never look
   stale (§5.4).
9. A group enable never switches on an unreleased route's flag, and group operations are audited
   per feature (§5.5a).
10. A route flag lives as long as its route; §15's release and removal text changes to match
    (§5.5b).
11. Two database users: Liquibase as owner, the application with insert-only audit rights (§5.6).
12. ff4j console tabs that need ff4j's own event audit are hidden if they fail, by overriding only
    the navigation fragment (§7).
