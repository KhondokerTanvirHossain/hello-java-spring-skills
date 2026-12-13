# keycloak

Sets an existing Keycloak realm up for the auth contract (guide §6), and checks that it holds.
The Keycloak team keeps the instance and the realm. This folder adds only what a system needs on
top of their realm, and changes nothing else.

**Status: proven by `scripts/build-keycloak-overlay.sh`.** The script starts the local stack
below, runs the overlay and the conformance check against it step by step, and tears it down. A
failure there is a bug to fix here.

| File | What it is |
|---|---|
| `apply-overlay.sh` | The overlay: idempotent, run with Keycloak's own `kcadm.sh` |
| `conformance.sh` | The check: configuration level, token level, Firebase mode |
| `overlay-lib.sh` | The shared loader of `overlay.env`, sourced by both scripts |
| `overlay.env.example` | One system's values; copy it to `overlay.env` |
| `compose.yml`, `realms/`, `demo.env` | The local demo: Keycloak 26.8.2, Postgres, an empty realm `demo` |
| `GO-LIVE.md` | The checklist for a system's first environment |

## What the overlay changes

It merges and never replaces. On a client or scope that already exists, it adds its redirect
URIs, post-logout URIs and default scopes to the lists, and removes nothing. It enforces only the
security fields, and reports each one it changes. The rest of the client stays the Keycloak
team's.

1. **The audience scope.** A client scope `<SYSTEM_AUDIENCE>-audience` with two of Keycloak's
   audience mappers. One puts `SYSTEM_AUDIENCE` into `aud`, in the access token and in
   introspection; the services check it. The other puts the gateway client into `aud`: Keycloak 26
   answers an introspection call only for a client in the token's audience, and the gateway
   introspects every token. The scope is a realm default scope and a default scope of the gateway
   and mobile clients.
2. **The gateway client** (confidential). Standard flow on; direct grants, implicit and service
   accounts off; PKCE S256. Redirect URI `<GATEWAY_BASE_URL>/login/oauth2/code/keycloak`,
   post-logout redirect `<GATEWAY_BASE_URL>/`. No back-channel logout URL: the gateway introspects
   every request, so a session ended in Keycloak stops the next call anyway. The same client
   authenticates the gateway's introspection calls.
3. **The mobile client** (public). Standard flow on, PKCE S256, direct grants and implicit off,
   redirect URIs from `MOBILE_REDIRECT_URIS`, and no web origins when the overlay creates it (an
   existing client keeps its web origins).
4. **Realm roles** from `ROLES`. Compared regardless of case, created in lower case, never
   deleted. A role the realm has in another case (`Patient`) is kept.
5. **Realm security settings**, raised and never lowered:
   - access token lifespan 300 s, or the realm's own value when it is shorter;
   - refresh tokens used once (`revokeRefreshToken=true`, `refreshTokenMaxReuse=0`);
   - brute-force detection: when it is on, every lockout field stays as the team set it; when it
     is off, the overlay turns it on (temporary lockout, `failureFactor=5`,
     `waitIncrementSeconds=60`, `maxFailureWaitSeconds=900`);
   - a password policy (`length(12) and notUsername and notEmail and passwordHistory(3)`), only
     when the realm has none.
6. **The audit console** (only when `AUDIT_CONSOLE_CLIENT_ID` and `AUDIT_CONSOLE_BASE_URL` are both
   set; one alone stops the overlay, naming both). The realm role `auditor`, and a confidential
   client `AUDIT_CONSOLE_CLIENT_ID`: standard flow on; direct grants, implicit and service accounts
   off; PKCE S256; redirect URI `<AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/keycloak`, post-logout
   redirect `<AUDIT_CONSOLE_BASE_URL>/`, no web origins. It carries a mapper `realm roles in ID
   token` (`realm_access.roles`, also in the access token and userinfo): the console reads the
   roles from the ID token, so a mapper without `id.token.claim` refuses every auditor. The overlay
   takes the audience scope off the client (a new client inherits it from the realm's defaults), and
   `audit-client` fails if it is back: the console's tokens reach no service. The client id must be
   its own: the gateway, mobile and test client ids and ids with white space are refused. The overlay prints where to read
   the client secret; it goes into the audit service's secret store as `AUDIT_CONSOLE_CLIENT_SECRET`.
   Give `auditor` to the people who may read the audit trail (support and the regulator's liaison),
   and to nobody else; the Keycloak team assigns it, the overlay never assigns it.
7. **The registry console** (only when `REGISTRY_CONSOLE_CLIENT_ID` and `REGISTRY_CONSOLE_BASE_URL`
   are both set; one alone stops the overlay). The realm role `platform-admin` and a client built as
   the audit console's, with two differences: it keeps the audience scope (as a default scope), because
   the registry's API takes only tokens whose `aud` holds `SYSTEM_AUDIENCE`, and it may also sign out
   to `<REGISTRY_CONSOLE_BASE_URL>/tenants`, the console's start page. The secret goes into the
   registry's secret store as `REGISTRY_CONSOLE_CLIENT_SECRET`.
8. **`basic`, `roles` and the audience scope as realm default scopes** (in a tenant realm the tenant
   scope too, see "Tenancy"). `sub` comes from `basic` since Keycloak 25. `roles` puts
   `realm_access.roles` into tokens and into introspection.

**It never touches** flows, the theme, identity providers (Google stays the team's), user
federation, events, the User Profile, the SSO and offline-session lifetimes, or the instance.

## Tenancy

With `TENANCY` unset the overlay is what it was: nothing below applies. With it set, the overlay also
ensures what a tenant needs, reported with the usual created, changed, added and kept lines. Every
mapper it adds for a tenant sets `access.token.claim`, `id.token.claim` and `introspection.token.claim`
to `true`: the gateway judges tenant claims from the introspection answer only.

**`TENANCY=tenant-realm`.** One realm per tenant. `TENANT_ID` is the slug (`[a-z][a-z0-9-]{1,30}`);
`KC_REALM` must equal `TENANT_REALM_PREFIX` (default `t-`) plus `TENANT_ID`, else the overlay exits 2
with `KC_REALM must be t-<slug>`. `GATEWAY_ORIGINS` is required, a comma list of origins
(`<scheme>://<host>[:<port>]`, no path).

- The client scope `<SYSTEM_AUDIENCE>-tenant` with a hardcoded `tenant_id=<TENANT_ID>` mapper, as a
  realm default scope and a default scope of the gateway, mobile, audit console and test clients.
- On each of those clients, a hardcoded client mapper `tenant_mode=realm`.
- The gateway client's redirect URIs become `<origin>/login/oauth2/code/tenant-<TENANT_ID>`, its
  post-logout redirect URIs `<origin>/` and its web origins `<origin>`, one of each per origin. They are
  added and never removed.
- With the audit console set, its client's redirect URI is `<AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/tenant-<TENANT_ID>`
  (the console's registration for this tenant), not `.../keycloak`. It is added and never removed. A tenant realm made
  before the overlay set it fails `audit-client` in `conformance.sh`; run the overlay on it once with the system's
  overlay file and that tenant's values, and it reports `added client <id>: redirectUris ...`:

  ```bash
  TENANCY=tenant-realm TENANT_ID=acme KC_REALM=t-acme KC_ADMIN_REALM=master \
    GATEWAY_ORIGINS=https://acme.example.org ./apply-overlay.sh --env overlay.env
  ```
- `--create-realm` creates `KC_REALM` (enabled) when it is missing, then runs the overlay as usual
  (`created realm <r>`). It needs an admin account that may create realms, so `KC_ADMIN_REALM=master`.
  Without `TENANCY=tenant-realm` it exits 2.

**`TENANCY=shared-realm`.** One realm with an organization per tenant (the organization's alias is the
slug). Organizations themselves are made through the admin API, not by the overlay.

- `organizationsEnabled=true`, raised and never lowered.
- The client scope `organization` (created when missing) with three mappers:
  `tenant_id` (`oidc-organization-membership-mapper`, `claim.name=tenant_id`, `multivalued=false`),
  `tenant_mode=organization` (hardcoded) and `organization` (`oidc-organization-membership-mapper`,
  `claim.name=organization`, `multivalued=true`, `addOrganizationId=true`).
- `organization` is an optional scope of the gateway and mobile clients (and of the test client), and of the
  audit console's client when it is configured, so an organization tenant's auditor signs in on the platform
  console with `openid organization` and gets that organization's `tenant_id`. Added, never removed. A token
  carries the tenant claims only when its request asks for `organization` (or `organization:<alias>`); without
  that scope it has none of the three claims.
- With the audit console configured, the realm role `platform-auditor` too (across tenants).
- The shapes Keycloak 26.8.2 gives, the same in the access token and in the introspection answer:

  | Claim | Value | Shape |
  |---|---|---|
  | `tenant_id` | `"acme"` | a string, not a list, despite the membership mapper |
  | `tenant_mode` | `"organization"` | a string |
  | `organization` | `{"acme": {"id": "<organization id>"}}` | an object of alias to `{"id"}` |

  The introspection answer of a tenant realm's token has `tenant_id` and `tenant_mode` (`"realm"`) as
  strings. An API client's token has `tenant_id` and `tenant_mode` (`"api-client"`) as strings.

**`--api-client SLUG`.** The whole overlay, then the client `api-<SLUG>`: confidential, service accounts
on, standard flow, implicit flow and direct grants off (client credentials only), default scopes
`basic`, `roles` and the audience scope, client mappers `tenant_id=<SLUG>` and `tenant_mode=api-client`
(hardcoded, access token, ID token and introspection), and the service account's realm roles
`API_CLIENT_ROLES` (comma list, each one of `ROLES`; added, never removed). With a tenant realm `SLUG`
must equal `TENANT_ID`. `API_CLIENT_AUTH` is `client-secret` (default) or `private-key-jwt`; the latter
sets `clientAuthenticatorType=client-jwt` and `jwks.url` from `API_CLIENT_JWKS_URL` (`https://`). The
overlay never prints the secret; its `secret:` line names where to read it.

## One realm serves one system

Realm roles, the token lifespan and refresh rotation are realm-wide in Keycloak. The overlay's
realm settings therefore apply to every client in the realm. That is safe only when the realm
belongs to one system. The overlay refuses a realm that already holds another system's audience
scope (a scope named `*-audience` other than `<SYSTEM_AUDIENCE>-audience`), before any change.

## Admin access

Ask the Keycloak team for an admin account scoped to the system's realm: a user of that realm with
the `realm-admin` role of its `realm-management` client. Do not use the master admin. The account
signs in on `KC_ADMIN_REALM`, which is the system's realm by default.

Both `kcadm.sh` and `conformance.sh` sign in with a password grant on the `admin-cli` client of
`KC_ADMIN_REALM`. If that realm's direct grant flow asks for an OTP or a captcha, the account
cannot sign in. Two ways out, both the Keycloak team's to set up:

- a direct grant flow override on that realm's `admin-cli` client, to a flow with username and
  password only;
- an account in the `master` realm that holds only the management roles of the system's realm
  (the `<realm>-realm` client's roles), with `KC_ADMIN_REALM=master`.

## `overlay.env`

Copy `overlay.env.example` to `overlay.env`, one per system and environment. The file holds
`KEY=value` lines, `#` comments and blank lines. It is parsed, never sourced.

A variable already set in the environment wins over the file. Each one whose value differs from
the file prints `note: <KEY> from the environment overrides <file>`, without the value; notes are
not changes. `ENVIRONMENT` is the exception for the test client and the token level: they are
refused when the file or the environment says `prod`, so an exported `ENVIRONMENT=dev` does not
lift a file's `prod`, and they are refused when the file and the environment both set it and
disagree.

| Key | Example | Meaning |
|---|---|---|
| `KC_URL` | `https://auth.dev.example` | the Keycloak server's public base URL |
| `KC_REALM` | `health` | the system's realm; it must exist |
| `KC_ADMIN_REALM` | `health` | the realm the admin account signs in on (default `KC_REALM`) |
| `SYSTEM_AUDIENCE` | `health-api` | the value in `aud`, and every service's `JWT_AUDIENCE` |
| `ROLES` | `patient,doctor,admin` | the union of the services' `elioo.security.roles` |
| `GATEWAY_CLIENT_ID`, `GATEWAY_BASE_URL` | `health-gateway`, `https://app.dev.example` | the gateway's client, and the address users reach the gateway on |
| `MOBILE_CLIENT_ID`, `MOBILE_REDIRECT_URIS` | `health-mobile`, `com.example.health:/oauth2redirect` | the mobile client, and its redirect URIs |
| `AUDIT_CONSOLE_CLIENT_ID`, `AUDIT_CONSOLE_BASE_URL` | `health-audit`, `https://audit.internal.example` | optional, both or neither: the audit console's client, and the address auditors reach the console on |
| `REGISTRY_CONSOLE_CLIENT_ID`, `REGISTRY_CONSOLE_BASE_URL` | `health-registry`, `https://registry.internal.example` | optional, both or neither: the tenant registry's console client, and its address |
| `TENANCY`, `TENANT_ID`, `TENANT_REALM_PREFIX`, `GATEWAY_ORIGINS` | `tenant-realm`, `acme`, `t-`, `https://acme.example` | optional, see "Tenancy" above |
| `API_CLIENT_ROLES`, `API_CLIENT_AUTH`, `API_CLIENT_JWKS_URL` | `doctor`, `private-key-jwt`, `https://…/jwks.json` | the API client of `--api-client`, see "Tenancy" above |
| `ENVIRONMENT` | `dev`, `staging` or `prod` | the test client and the token level run in `dev` and `staging` only; any other value refuses the overlay (exit 2) |
| `TEST_USERNAME`, `TEST_ROLE`, `TEST_USER_ATTRIBUTES` | `conformance-user`, `patient`, `mobile=01700000000` | the test user (dev and staging only) |

**Never in the file.** Admin credentials and secrets come from the environment only. The overlay
refuses a key named `KC_ADMIN_USER`, or one containing `PASSWORD` or `SECRET`, and names the key
without its value. It also refuses any key that is not in the table above.

| Environment variable | Meaning |
|---|---|
| `KC_ADMIN_USER`, `KC_ADMIN_PASSWORD` | the realm admin account |
| `TEST_USER_PASSWORD` | the test user's password (`--test-client` and `--tokens` only) |
| `KCADM` | a local `kcadm.sh`; unset, the overlay runs the stock image with `docker run` |
| `KC_DOCKER_NETWORK` | the docker network that reaches `KC_URL` (`docker run` only) |
| `KEYCLOAK_IMAGE` | the image whose `kcadm.sh` runs (default `quay.io/keycloak/keycloak:26.8.2`) |

## Running it

```bash
export KC_ADMIN_USER=health-overlay
read -rs KC_ADMIN_PASSWORD && export KC_ADMIN_PASSWORD
./apply-overlay.sh --env overlay.env
```

Nothing is installed: by default each `kcadm.sh` call runs in the stock Keycloak image
(`docker run --rm … --entrypoint /opt/keycloak/bin/kcadm.sh`). Set `KCADM` to use a local
`kcadm.sh` instead. When Keycloak is only reachable on a docker network, set `KC_DOCKER_NETWORK`.
The password reaches `kcadm` through `KC_CLI_PASSWORD`, never a command line.

In that container, `localhost` is the container itself. For a Keycloak on your own machine, set
`KC_URL` to `http://host.docker.internal:<port>` (Docker Desktop), set `KC_DOCKER_NETWORK=host`
(Linux), or set `KCADM` to a local `kcadm.sh`.

**Re-running.** Every object is looked up by name, so a second run prints `overlay: 0 changes`.
To change something later, change `overlay.env`, run the overlay again, and export the realm
again.

## Order of setup, and the record

1. The Keycloak team creates the instance and the realm.
2. You run the overlay against it.
3. The conformance check passes.
4. The realm is exported, and the export is kept in the system's repository as the record.

Keycloak is the source of truth; the export is the record. The overlay never reads the export.
Client secrets must not be in it: use an export that masks them (the admin console's partial
export does), and check before you commit it.

## What it prints

One line per action, then the client-secret hint, then the count:

```text
created client-scope health-api-audience
changed client health-gateway: directAccessGrantsEnabled true -> false
added client health-gateway: redirectUris https://app.dev.example/login/oauth2/code/keycloak
kept role Patient (matches patient regardless of case)
secret: read it in the admin console (Clients › health-gateway › Credentials) or with kcadm get clients/<id>/client-secret; ...
overlay: 3 changes
```

The shapes are `created <kind> <name>`, `changed <kind> <name>: <field> <old> -> <new>`,
`added <kind> <name>: <list> <value>`, `removed <kind> <name>` and
`kept <kind> <name>: <what> (<reason>)`. Kept lines are not changes.

Exit 0 when done. Exit 1 with `FAIL overlay: <reason>`: the server is unreachable, the realm is
missing, the realm holds another system's audience scope, or a `kcadm` call failed (the line
names the step). Exit 2 for usage or a refused input: a secret or unknown key in the file, a
missing variable, `--test-client` in prod or with an `ENVIRONMENT` the file and the environment
disagree on.

## The test client (dev and staging only)

```bash
read -rs TEST_USER_PASSWORD && export TEST_USER_PASSWORD
./apply-overlay.sh --env overlay.env --test-client
```

After the overlay, this adds the confidential client `<SYSTEM_AUDIENCE>-conformance`, with direct
grants on and the audience, `basic` and `roles` scopes. Its direct grant goes through Keycloak's
built-in `direct grant` flow, set as an override on this client only; the realm's own flows stay
as they are. It also adds the test user `TEST_USERNAME`: first and last name, a verified email,
every `TEST_USER_ATTRIBUTES` pair, no required action, the realm role `TEST_ROLE` (default: the
first of `ROLES`), and the password from `TEST_USER_PASSWORD`. Set `TEST_USER_ATTRIBUTES` to
whatever the realm's User Profile requires, or the sign-in fails with "Account is not fully set
up". The password must meet the realm's password policy.

`--test-client` is refused, before any call, when `ENVIRONMENT=prod` in the file or the
environment, or when the two disagree. `./apply-overlay.sh --remove-test-client`
deletes the client and the user, and nothing else. It works in every environment. Run it before
prod.

## Conformance

```bash
./conformance.sh --env overlay.env            # configuration level, every environment
./conformance.sh --env overlay.env --tokens   # and the token level, dev and staging only
```

Each check prints `ok   <check>` or `FAIL <check>: <detail>`, then
`conformance: <p> passed, <f> failed`. Exit 0 when all pass, 1 when any fails, 2 for usage or a
refusal.

- **Configuration** (12 checks, plus `audit-role` and `audit-client` when both audit console keys
  are set, and `registry-role` and `registry-client` when both registry console keys are set;
  read-only): `discovery`, `key-set`, `roles-exist`,
  `audience-scope`, `audience-scope-default-gateway`, `audience-scope-default-mobile`,
  `realm-default-scopes`, `gateway-client`, `mobile-client`, `token-lifespan`,
  `refresh-rotation`, `brute-force`. The client checks read what the overlay sets: confidential or
  public, PKCE `S256`, no direct grants, implicit flow or service accounts, and for a console its
  realm-roles ID-token mapper (the audit console without the audience scope, the registry console
  with it as a default scope). `token-lifespan` reads the realm's value and each managed client's
  own `access.token.lifespan`, which overrides it (absent, or 1 to 300).
- **Tokens** (7 more; needs `--test-client` first and `TEST_USER_PASSWORD`; runs only when
  `ENVIRONMENT` is `dev` or `staging`, and is refused before any call when the file or the
  environment says `prod` or the two disagree): the test user signs in through the test client.
  `token-sub`, `token-aud`, `token-roles` and `token-lifetime` check the access token.
  `introspection-active` and `introspection-claims` check the gateway client's introspection
  answer. Then the user's sessions are ended through the admin API, and
  `introspection-after-logout` checks that the same token is now inactive.

## Conformance per tenant realm

With `TENANCY` set, the same script checks the tenancy configuration as well; the checks above stay.

- `TENANCY=tenant-realm`: `tenant-scope` (the scope, its `tenant_id` mapper and its default-scope
  assignments), `tenant-mode-clients` (the `tenant_mode=realm` mapper on each managed client). With
  `--tokens`, `token-tenant-id` and `token-tenant-mode` read the test user's access token.
- `TENANCY=shared-realm`: `organizations-enabled`, `organization-tenant-mapper` (the scope and its three
  mappers, and the scope on the gateway, mobile and, when set, audit console clients).
- `--api-client SLUG`: `api-client` (the mappers, the service account and its roles, no direct grants);
  with `--tokens`, `client-token-tenant` signs in with client credentials (the secret is read through the
  admin API and never printed) and checks `tenant_id`, `tenant_mode` and `aud`.
- `--each-tenant-realm`: lists the realms named `$TENANT_REALM_PREFIX*` through the admin API and runs
  the configuration level on each, with `KC_REALM=<realm>` and `TENANT_ID=<realm minus prefix>`. It prints
  `realm <name>: <p> passed, <f> failed` for each (and the failed checks), then the usual total line.
  `--tokens` and `--api-client` do not go with it.

**Firebase mode.** For a Firebase system, the same script checks an ID token of a user who has a
role. It reads no overlay file and needs no Keycloak:

```bash
./conformance.sh --firebase health-dev --token -   # the token on stdin
```

It checks `firebase-discovery`, `firebase-iss`, `firebase-aud`, `firebase-sub` and
`firebase-roles`. It does not check the signature: the gateway's Firebase adapter verifies it.

## Custom claims: declare them in the User Profile first

A system that later wants a custom claim from a user attribute must first declare that attribute
in the realm's User Profile. Keycloak 26 drops undeclared attributes silently. The overlay does
not touch the User Profile, so ask the Keycloak team.

## Session length

How long a user stays signed in is decided by the realm's **SSO Session Idle** and **SSO Session
Max**, and for mobile apps with offline tokens by **Offline Session Idle** and **Offline Session
Max** (Realm settings › Sessions). These are the Keycloak team's settings; the overlay does not
change them. The gateway still asks Keycloak on every request, so a session ended in Keycloak
stops the next call, however long the refresh token would have lived.

## The local demo

```bash
docker compose -f compose.yml up -d --wait
TEST_USER_PASSWORD=... docker compose -f compose.yml --profile overlay run --rm overlay
docker compose -f compose.yml down -v
```

Stock Keycloak 26.8.2 in `start-dev` with Postgres, and an empty realm `demo` imported from
`realms/`. The console is at `http://localhost:18080` (admin / admin, local only). The `overlay`
service is a one-shot that runs `apply-overlay.sh --env demo.env --test-client`. Set
`KEYCLOAK_IMAGE` to run the Keycloak team's own image instead of the stock one.

## The four values per service

| Setting | Value |
|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | `https://auth.example/realms/<realm>`, the public issuer |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | `http://keycloak:8080/realms/<realm>/protocol/openid-connect/certs`, the internal address |
| `JWT_AUDIENCE` | `SYSTEM_AUDIENCE` |
| `elioo.security.roles-claim` | `realm_access.roles` |

With `jwk-set-uri` set, Spring Boot fetches the keys inside the cluster and still checks `iss`
against the public issuer. The gateway gets the provider `keycloak` with the issuer, the gateway
client's id and its secret (from the secret store), and Keycloak's internal token and
introspection URLs.
