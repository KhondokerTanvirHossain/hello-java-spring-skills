# Auth: one contract, two providers — design

Status: approved by Tanvir, 2026-12-03 (build after all four platform designs are confirmed);
amended 2026-12-03 by the gateway design: no back-channel logout URL, internal `jwk-set-uri`,
the auth host behind the gateway (GO-LIVE)
Part of: platform pieces the skill provides — flags server, auth, gateway, event messaging
(designed in that order; built after all four designs are confirmed).
Depends on: guide §6 (security, D4, P20); the gateway decisions (introspection on every request,
BFF for web, PKCE for mobile, fail closed).

## 1. Intent

Every service already verifies a JWT itself (§6), and the gateway will ask the auth server about
every request (RFC 7662). Nothing in the skill yet says *which* auth server, or what it must issue.
Tanvir runs two kinds of systems:

- **Complicated ones on Keycloak.** A separate team runs Keycloak well, with its own base image
  (custom login steps: captcha, OTP through an HTTP gateway, policy check, login notification,
  single session, legacy-user federation), a realm template and generator, and onboarding guides.
  One Keycloak instance per project, with its own Postgres.
- **Simple ones and PoCs on Firebase**, where the point is no auth server to run at all.

The engineer picks one when a system starts. This design fixes **one contract** that the gateway
and every service rely on, says how each provider meets it (and, for Firebase, where it knowingly
does not), and gives the skill the pieces to set a Keycloak realm up for the contract and check it.

What success looks like: an engineer starting a Keycloak system runs one overlay script against
the realm the Keycloak team created, sets four environment values on the gateway and the services,
runs the conformance check, and every service accepts the realm's tokens with the right roles; an
engineer starting a PoC creates a Firebase project, sets the same values to Firebase's, assigns a
role with one command, and the same services accept Firebase tokens.

## 2. Goals, non-goals, anti-goals

Goals
- One contract, written in guide §6, that the gateway and the kit depend on; nothing in a service's
  code depends on the provider (Tanvir: provider chosen per system, 2026-12-03).
- Keycloak for complicated systems, Firebase for simple ones and PoCs (Tanvir).
- A Keycloak overlay the skill ships, applied on top of any realm, including one made from the
  Keycloak team's template (Tanvir: approach A).
- A conformance check that proves a realm meets the contract.
- The kit reads Keycloak's role shape as it is, so the Keycloak team configures nothing extra for
  roles (Tanvir, 2026-12-03).

Non-goals (now)
- Spring Authorization Server, or any auth server we build (Tanvir: dropped).
- Running, hosting or upgrading Keycloak. The Keycloak team owns the instance, the base image, the
  login flows, the theme, MFA and the realm's existence; the skill adds to a realm, never creates
  the instance.
- Client credentials or any machine identity in the contract. A call made for a user forwards that
  user's token; work with no user behind it goes through event messaging (Tanvir, 2026-12-03).
- Fine-grained policies in the auth server (Keycloak Authorization Services, UMA). Services own
  authorization: role paths and record checks (§6, D4).
- Multi-tenancy claims (`tenant_id`). The skill has no tenancy model.
- BFF sign-in on Firebase. Firebase web apps use bearer tokens like mobile (Tanvir: simplicity is
  the point of that profile).
- MFA on Firebase (needs the Identity Platform upgrade).
- Moving the flags server's console accounts or service tokens to the auth server.

Anti-goals (a failure even if it works)
- A service's code or the kit branching on the provider.
- The overlay weakening a setting the Keycloak team set (a shorter password policy, lockout off, a
  longer token).
- The overlay touching the Keycloak team's login flows, theme, identity providers or federation.
- A token without `sub`, or accepted without an audience check, on either provider.
- Firebase presented as meeting the contract fully. Its gaps are written down where engineers
  choose.
- Secrets (client secret, admin password, Firebase service-account key) in git or in a realm file.

## 3. Decided with Tanvir (2026-12-03)

| Question | Decision |
|---|---|
| Which providers | Keycloak (complicated systems), Firebase (simple ones, PoCs); chosen per system at the start |
| Spring Authorization Server | dropped; not used any more |
| Service-to-service | forward the user's token only; no client credentials in the contract |
| Firebase web sign-in | bearer tokens in the browser, like mobile; no BFF on that profile |
| Keycloak instance | run by the Keycloak team, standards theirs; the skill does not run Keycloak |
| Roles shape | the kit reads a claim path (`realm_access.roles` on Keycloak) and matches role names case-insensitively |
| Audience | `aud` names **the system** (for example `health-api`), not each service |
| The Keycloak piece | A: the skill ships its own overlay, compose, go-live checklist and conformance check; not fed into the team's generator |

## 4. Approaches considered

For the provider set: contract plus profiles (chosen) against "Keycloak only" (Tanvir wants
no-server PoCs) and "build our own auth server" (dropped with Spring Authorization Server).

For the Keycloak piece:
- **A. A platform overlay the skill ships — chosen.** An idempotent script adds what the contract
  needs to any realm: clients, the audience scope, roles, security settings. It leaves login flows
  and the image alone. Cost: the realm has two sources of setup (the team's generator, then our
  overlay); settled by order (§5.4) and the realm export as the record.
- B. Add the contract's questions to the Keycloak team's generator. One place, but the skill would
  depend on another team's repository and releases, and skill content stays free of employer
  names, so it could not ship there.
- C. A complete Keycloak setup of our own. Duplicates what the Keycloak team does well.

Firebase has one sensible shape: it is a hosted service, so the skill ships configuration, the
gateway's adapter (gateway design) and a role tool.

## 5. The design

### 5.1 The contract (guide §6)

What any provider must give, and what the kit and the gateway assume:

| # | The contract | Keycloak | Firebase |
|---|---|---|---|
| C1 | OIDC discovery at `<issuer>/.well-known/openid-configuration` and a public key set | yes | yes (`https://securetoken.google.com/<project>`) |
| C2 | Signed JWT access tokens (RS256) | yes | the ID token is the access token |
| C3 | `sub` on every token: the user's stable id | yes | the Firebase uid |
| C4 | `aud` contains the **system's** audience | audience mapper (overlay) | the project id: one project per system and environment |
| C5 | Roles at a configured claim path | `realm_access.roles`, realm roles | top-level `roles`, a custom claim |
| C6 | Access tokens live ≤ 5 minutes | 300 s | **1 hour (relaxed)** |
| C7 | The gateway can ask, per request, whether a token is still good | RFC 7662 introspection with the gateway's client | **Admin SDK verify with revocation check (relaxed: not RFC 7662)** |
| C8 | Web sign-in through the gateway (authorization code, confidential client, BFF) | gateway client (overlay) | **none: web uses bearer (relaxed)** |
| C9 | Mobile sign-in: authorization code + PKCE (S256), public client, refresh tokens | mobile client (overlay) | Firebase SDK |
| C10 | Refresh tokens used once (rotation) | realm setting (overlay) | Firebase's own |
| C11 | Lockout after repeated failed sign-ins | brute-force detection (overlay) | **Firebase's own abuse limits (relaxed: not configurable)** |
| C12 | Sign-out ends the session, and C7 then says "inactive" | RP-initiated logout; session end | **sign-out does not revoke; revoking a user does (relaxed)** |
| C13 | Roles and accounts managed outside the services | Keycloak admin console | the role tool (§5.7) |

**Firebase relaxations, in one place.** The guide lists C6, C7, C8, C11 and C12 as relaxed on
Firebase, with what each costs: a stolen token works up to an hour unless the user is revoked;
anything in the browser can read the token (XSS); lockout is Google's, not ours; a plain sign-out
leaves the last token valid until it expires. The rule in the guide: **if a system cannot accept
these, it uses Keycloak.**

**What the engineer sets, per system and environment:**

| Setting | Where | Keycloak | Firebase |
|---|---|---|---|
| `spring.security.oauth2.resourceserver.jwt.issuer-uri` | every service | `https://<kc-host>/realms/<realm>` | `https://securetoken.google.com/<project>` |
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | every service | Keycloak's internal key-set URL, so keys are fetched inside the cluster while `iss` is checked against the public issuer (gateway design §5.2) | not set |
| `JWT_AUDIENCE` | every service | the system's audience | the project id |
| `elioo.security.roles-claim` | every service | `realm_access.roles` | `roles` (the default) |
| provider and its credentials | the gateway (gateway design) | `keycloak`: issuer, client id, client secret | `firebase`: project id, service-account key |

### 5.2 Kit changes (both stacks)

- **Roles from a claim path.** `elioo.security.roles-claim` accepts a dotted path
  (`realm_access.roles`) as well as a top-level name (`roles`, still the default). The kit's own
  converter walks the path; a missing or non-list value means no roles, never an error.
- **Role names match regardless of case.** Each role read from the token is upper-cased
  (`Locale.ROOT`) before `ROLE_` is added, so Keycloak's `doctor` meets `hasRole("DOCTOR")`. The
  same normalisation applies to the `trust-gateway` roles header. Role segments in paths stay
  lower-case (unchanged).
- Roles the service does not know (Keycloak's `offline_access`, `uma_authorization`,
  `default-roles-<realm>`) are harmless: they match no route.
- **Wording:** §6 and D4 say `aud` names the system, not the service, and why: one user token is
  forwarded from service to service, so every service of the system must accept it; the check
  still refuses tokens the same issuer made for another system. `JWT_AUDIENCE` is unchanged as a
  setting, and the start-up refusal without an audience stays.
- Tests on both stacks: a token with roles at `realm_access.roles` and lower-case names reaches a
  role route; a token whose path is missing gets 403 on a role route, 200 on a public one; a dotted
  path whose middle is not an object gives no roles, not a 500; the existing tests unchanged.
- Locally nothing changes: the mock issuer keeps the top-level `roles` claim and the default
  `roles` setting.

### 5.3 The Keycloak overlay (`platform/keycloak/`)

**One realm serves one system** (the Keycloak team's model is one instance per project; a project
is a system). Realm roles, the access token lifespan and refresh rotation are realm-wide in
Keycloak, so the overlay's realm settings apply to every client in the realm; that is safe only
because the realm is the system's alone. The README and `GO-LIVE.md` say so, and the overlay refuses
to run when the realm already carries another system's audience scope (a scope named
`*-audience` other than this system's).

One script, `apply-overlay.sh`, run with Keycloak's own `kcadm.sh` from the stock Keycloak image
(`docker run --rm … --entrypoint /opt/keycloak/bin/kcadm.sh`), so nothing is installed locally. It
reads a per-system file `overlay.env` (an example is shipped) and admin credentials from the
environment. It is **idempotent**: every object is looked up by name and created or updated; a
second run changes nothing.

`overlay.env` holds:

| Key | Example | Meaning |
|---|---|---|
| `KC_URL`, `KC_REALM` | `https://auth.dev.example`, `health` | the realm, which must exist |
| `SYSTEM_AUDIENCE` | `health-api` | the value in `aud`; every service's `JWT_AUDIENCE` |
| `ROLES` | `patient,doctor,admin` | realm roles to ensure: the union of the services' `elioo.security.roles` |
| `GATEWAY_CLIENT_ID`, `GATEWAY_BASE_URL` | `health-gateway`, `https://app.dev.example` | the gateway's client and the public address users reach it on |
| `MOBILE_CLIENT_ID`, `MOBILE_REDIRECT_URIS` | `health-mobile`, `com.example.health:/oauth2redirect` | the mobile client and its redirect URIs |
| `ENVIRONMENT` | `dev` / `staging` / `prod` | `prod` refuses the test client (§5.5) |

What it ensures. **A client or scope that already exists is merged, not replaced**: the overlay
adds its redirect URIs, post-logout URIs and default scopes to the existing lists and never removes
an entry; it enforces only the security fields — client type (confidential or public), PKCE S256,
standard flow on, direct grants, implicit and service accounts off, and its audience scope as a
default scope — and reports each field it changed. Everything else on an existing client stays the
Keycloak team's.

1. **The audience scope.** A client scope `<SYSTEM_AUDIENCE>-audience` with Keycloak's audience
   mapper (`included.custom.audience = SYSTEM_AUDIENCE`, in the access token and in introspection),
   attached as a **default** scope to the gateway and mobile clients.
   *Amended 2026-12-04 (build):* the same scope carries a second audience mapper, `gateway-audience`
   (`included.client.audience = <GATEWAY_CLIENT_ID>`, in the access token and in introspection, not in
   the ID token), because Keycloak 26.8.2's introspection refuses a caller that is not in the token's
   `aud`. Tokens therefore carry the system audience and the gateway client id; the services' C4 check
   is containment, so it is unaffected.
2. **The gateway client** (confidential): standard flow on (BFF sign-in), direct grants off,
   implicit off, service accounts off; redirect URI `<GATEWAY_BASE_URL>/login/oauth2/code/keycloak`;
   post-logout redirect `<GATEWAY_BASE_URL>/`; no back-channel logout URL (the gateway design
   drops back-channel logout: introspection on every request already stops a session ended in
   Keycloak); PKCE S256 required as well. The same client authenticates the gateway's
   introspection calls. The script prints where to read the client secret (Keycloak generates it;
   it goes into the gateway's environment, never a file in git).
3. **The mobile client** (public): standard flow on, PKCE S256 required, direct grants off;
   redirect URIs from `MOBILE_REDIRECT_URIS`; no web origins.
4. **Realm roles** from `ROLES`, lower-case, created if missing; never deleted.
5. **Realm security settings**, raised and never lowered:
   - access token lifespan 300 s, or the realm's own value if shorter;
   - refresh tokens used once (`revokeRefreshToken = true`, `refreshTokenMaxReuse = 0`);
   - brute-force detection: **if it is already on, every lockout field is left as the team set it**
     and reported; if it is off, the overlay turns it on with temporary lockout,
     `failureFactor = 5`, `waitIncrementSeconds = 60`, `maxFailureWaitSeconds = 900`
     (a wait growing by a minute per further failure, at most 15 minutes);
   - a password policy (`length(12) and notUsername and notEmail and passwordHistory(3)`) **only
     when the realm has none**; an existing policy is the Keycloak team's and stays;
   - the `basic` and `roles` scopes are realm default scopes: since Keycloak 25 `sub` comes from
     `basic`, and `roles` puts `realm_access.roles` into tokens and introspection; a realm missing
     either gets it back as a default scope.
6. **Nothing else.** Flows, theme, identity providers (Google stays the team's realm config),
   federation, events, User Profile and the instance are not touched. A custom claim a system
   wants later must first be declared in the realm's User Profile (Keycloak 26 drops undeclared
   attributes silently); the README says so.

Mobile sessions: how long a mobile user stays signed in is the realm's SSO and offline-session
settings, which are the Keycloak team's; the overlay does not change them, and the README says
which settings decide it. The gateway still asks on every request, so a session ended in Keycloak
stops the next call however long the refresh token would have lived.

### 5.4 Order of setup, and the record

1. The Keycloak team creates the instance and the realm (their image, template and generator).
2. The engineer runs the overlay against it.
3. The conformance check (§5.5) passes.
4. The realm is exported (the team's existing practice) and the export is kept in the system's
   repository as the record; secrets are not in it.

A change later is a change to `overlay.env` and a re-run, then a new export. The overlay never
reads the export; Keycloak is the source of truth, the export is the record.

### 5.5 The conformance check (`platform/keycloak/conformance.sh`)

Shell with `curl` and `jq`; run by hand and by the build script against the demo realm. Two
levels:

- **Configuration (every environment, prod included):** with read access to the realm through the
  admin API — discovery and key set reachable; realm roles from `ROLES` exist; the audience scope
  exists and is a default scope on both clients; `basic` and `roles` are realm default scopes; the gateway client is confidential with standard
  flow and without direct grants; the mobile client is public with PKCE S256 and without direct
  grants; access token lifespan ≤ 300 s; refresh rotation on; brute-force detection on.
- **Tokens (dev and staging only; refused when `ENVIRONMENT=prod`):** the overlay, run with
  `--test-client`, adds a confidential client `<system>-conformance` with direct grants on, the
  audience scope, and a per-client direct-grant flow override pointing at Keycloak's built-in
  `direct grant` flow (a client setting on the test client only: the realm's own flows, which may
  hold the team's OTP, captcha or policy steps, are not touched). It adds a test user who satisfies
  the realm's User Profile — first name, last name, email with `emailVerified = true`, and any
  attribute the profile requires, taken from `TEST_USER_ATTRIBUTES` in `overlay.env`
  (`mobile=01700000000`) — with no pending required action, one role, and a password from the
  environment. A user missing any of these fails the direct grant with "Account is not fully set
  up". The check signs that user in, then
  asserts: `sub` present; `aud` contains `SYSTEM_AUDIENCE`; `realm_access.roles` holds the role;
  `exp - iat ≤ 300`; introspection with the gateway client says `active: true` and carries the
  audience and roles; after the user's sessions are ended through the admin API, introspection
  says `active: false`. `--remove-test-client` deletes both.

Every failed assertion is printed by name; the script exits non-zero on any.

### 5.6 Demo and go-live (`platform/keycloak/`)

- **`compose.yml`**: stock Keycloak (`quay.io/keycloak/keycloak:26.8.2`, `start-dev`) with its
  Postgres, a starter realm import (an empty realm `demo`), and a one-shot container that runs the
  overlay with `--test-client`. Any base image can replace the stock one through one variable
  (`KEYCLOAK_IMAGE`), so the Keycloak team's image works the same.
- **The demos** (`demo/`, `demo-servlet/`) switch from the mock issuer to this Keycloak **when the
  gateway is built** (the gateway's BFF sign-in and introspection need a real server); until then
  they keep the mock. Services' own integration tests keep signing tokens with the test key (§6,
  unchanged).
- **`GO-LIVE.md`**, the checklist for a system's first environment, in order: what to ask the
  Keycloak team for (an instance and realm, the admin access the overlay needs, a hostname reachable
  by the gateway and by users); run the overlay; put the gateway client's secret in the gateway's
  secret store; set the four values on the services and the gateway (§5.1); run the conformance
  check; export the realm; ask the Keycloak team to put Keycloak's public host behind the gateway
  (the auth host, gateway design §5.2) and to run it with `hostname-backchannel-dynamic=true`;
  confirm the gateway routes only the auth-host allowlist, never `/admin` or the introspection
  endpoint (the gateway design's rule).
- **`README.md`**: what the overlay changes and what it never touches, `overlay.env`, re-running,
  the User Profile note, which realm settings decide session length.

### 5.7 The Firebase profile (`platform/firebase/`)

- **`README.md`**: create one Firebase project per system and environment; enable the sign-in
  providers wanted (Google, email link, phone); web and mobile apps use the Firebase SDK and send
  `Authorization: Bearer <ID token>`; set the four values (§5.1); create a service-account key for
  the gateway and the role tool, kept in the secret store; **the relaxations (§5.1) in a box at the
  top**, with "if you cannot accept these, use Keycloak".
- **The role tool** (`platform/firebase/roles-tool`): a small Java application (Gradle
  `application`, `firebase-admin` 9.12.0) that sets and shows a user's roles as the custom claim
  `roles`: `./gradlew run --args="set user@example.com doctor,admin"`, `show <email>`, and
  `revoke <email>` (revokes the user's refresh tokens, so the gateway's revocation check refuses
  their tokens at once). It reads the service-account key from `GOOGLE_APPLICATION_CREDENTIALS`.
  It is the PoC's whole admin surface; a role change reaches the user's token at its next refresh
  (up to an hour) or when the app forces one.
- **Conformance on Firebase** is the same shell check's token level, given a token the engineer
  copies from the app (`conformance.sh --firebase <project> --token <id-token>`): issuer, `aud` =
  project, `sub`, `roles` present. It needs a real project, so it is not part of the build.
- The gateway's Firebase adapter (verify with revocation check, fail closed) belongs to the
  gateway design.

### 5.8 Where things live and what changes in the skill

- `skills/elioo-java-style/platform/keycloak/`: `apply-overlay.sh`, `overlay.env.example`,
  `conformance.sh`, `compose.yml`, `README.md`, `GO-LIVE.md`.
- `skills/elioo-java-style/platform/firebase/`: `README.md`, `roles-tool/`.
- Guide §6: the contract table (C1–C13), the per-system settings, the Firebase relaxations, "choose
  the provider at the start", `aud` names the system, the claim path and case rule.
- Kit, both stacks: §5.2. Tests as listed there.
- `decisions.md`: a new entry, **P48 Auth contract and providers** (P47 is the flags server's),
  and D4's audience wording.
- `SKILL.md`: names the trigger ("set up auth", "Keycloak realm", "Firebase auth").
- `RULES.md`: the claim-path and case rules as kit-enforced lines; "a token's audience names the
  system" as a convention.
- `scripts/build-keycloak-overlay.sh` (or a mode of the existing build script): brings
  `compose.yml` up, waits for health, runs the overlay twice (the second run must report no
  changes), runs `conformance.sh` at both levels, tears down.

## 6. Security notes

- The overlay needs a realm admin; the README asks the Keycloak team for a realm-scoped admin
  account (not the master admin) and the script never stores it.
- The gateway client's secret leaves Keycloak only into the gateway's secret store.
- The test client is the only client with direct grants; it exists in dev and staging only, and
  the check refuses prod. Conformance in prod is configuration-level.
- No implicit flow, no direct grants on real clients, PKCE on both real clients.
- Firebase's service-account key can set anyone's roles: it lives in the secret store, used by the
  gateway and the role tool only.

## 7. Failure modes

| Failure | What happens |
|---|---|
| Keycloak unreachable | services cannot fetch keys at start / on rotation → 503 (§6); the gateway's introspection fails closed → 503 (gateway design) |
| Overlay run against a realm that does not exist | stops with the realm name; creates nothing |
| Overlay re-run | no changes reported |
| Overlay run on a realm holding another system's audience scope | stops, naming the scope; changes nothing |
| A client already exists with the team's extra settings | merged: lists added to, security fields enforced and reported, nothing removed |
| A realm setting stricter than the overlay's | kept; the overlay reports it as kept |
| Conformance token level in prod | refused before any change |
| Firebase revocation check cannot reach Google | the gateway fails closed → 503 |
| Firebase role changed | effective at the user's next token refresh (≤ 1 h) |
| Role path missing in a token | no roles: role routes 403, public routes fine |

## 8. Left to the builder

- `kcadm` command details, lookup-by-name idioms and how "no change" is detected and reported.
- The starter realm import's exact contents (an empty realm plus whatever `start-dev` needs).
- Whether the build mode is a new script or a mode of `build-sample.sh`.
- The role tool's output format.
- How the kit's converter is shared across stacks (common module, as `SecurityProperties` is).

## 9. My calls (for Tanvir to check)

1. **The overlay raises, never lowers**: lifespan, lockout and password policy keep the Keycloak
   team's value when it is stricter; the password policy is set only when the realm has none.
2. **Lockout values**: when the realm has lockout off, 5 failures, then a wait growing by a minute
   per further failure up to 15 minutes. When the team already turned it on, their values stay as
   they are, all of them.
3. **One confidential gateway client does both BFF sign-in and introspection**, rather than two
   clients.
4. **Session length is the Keycloak team's**: the overlay does not set SSO or offline-session
   lifetimes; the gateway's per-request check makes them safe either way.
5. **Conformance has two levels**; token checks use a direct-grant test client in dev and staging
   only; prod gets the configuration check.
6. **Demos move to Keycloak only when the gateway is built**; services' tests keep the test key.
7. **Firebase's admin surface is a command-line role tool**, not a web page; it also revokes a
   user.
8. **One Firebase project per system and environment**, so `aud` names the system there too.
9. **Not in the contract**: UMA, `tenant_id`, client credentials, MFA settings (all the team's or
   out of scope).
10. **Decision id P48**, P47 being the flags server's.
11. **One realm serves one system**, following the Keycloak team's one-instance-per-project model.
    The realm-wide settings the overlay raises (token lifespan, refresh rotation) then affect only
    that system; the overlay refuses a realm that already holds another system's audience.
12. **Existing clients are merged, never replaced**: our URIs and scopes are added, the security
    fields are enforced and reported, nothing of the team's is removed.
13. **The test client gets its own direct-grant flow override** to Keycloak's built-in flow, so the
    team's custom login steps never block the conformance check; the realm's flows are untouched.
    The test user fills every field the realm's User Profile requires.
14. **The overlay keeps `basic` a default scope** (it carries `sub` since Keycloak 25), an
    exception to "touch nothing else" because without it tokens lose `sub`.
