# Auth providers: Keycloak overlay and Firebase (P48) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The skill ships the pieces that set an auth server up for the one auth contract:
- a Keycloak overlay (`apply-overlay.sh`) that is idempotent, merges and never replaces, and
  raises and never lowers;
- a conformance check at two levels (configuration and tokens), plus a Firebase mode;
- a local Keycloak with a starter realm, and the README and go-live checklist;
- the Firebase profile with a role tool;
- the contract written into guide §6 as a new subsection, decision P48, and the skill's trigger
  and rules.

**Architecture:**
- **Keycloak (`skills/elioo-java-style/platform/keycloak/`):** Bash scripts.
  - `apply-overlay.sh` drives Keycloak's own `kcadm.sh`. It uses a local copy when `KCADM` is set
    (the compose one-shot container); otherwise it runs the stock image through `docker run`.
  - `conformance.sh` uses `curl` and `jq` against the public and admin endpoints.
  - Both read `overlay.env` through one shared loader (`overlay-lib.sh`).
  - `scripts/build-keycloak-overlay.sh` is the integration test. It brings up the local Keycloak,
    simulates a Keycloak team's realm (a role in another case, an existing gateway client, a
    required User Profile attribute, a stricter realm, another system's realm), runs the overlay
    and the check, asserts every line that matters, and tears everything down.
- **Firebase (`skills/elioo-java-style/platform/firebase/`):** a README and `roles-tool/`, a
  standalone Gradle `application`. It is unit-tested against a mocked `FirebaseAuth`.
- **Skill text:**
  - a NEW subsection in guide §6 and new rule lines appended to §6's `### Rules`;
  - P48 in `decisions.md`;
  - the `SKILL.md` trigger;
  - a `platform` part in `check-skill.sh`.

**Tech Stack:**
- Keycloak 26.8.2 (`quay.io/keycloak/keycloak:26.8.2`) and `kcadm.sh`;
- Postgres 17 (`postgres:17-alpine`);
- Docker Compose v2 (`--wait`);
- Bash, `curl` and `jq`;
- Java 25 and Gradle 9.9.2 (wrapper);
- `com.google.firebase:firebase-admin` 9.12.0;
- JUnit 6.1.3 (BOM), Mockito 5.25.0 and AssertJ 3.27.7.

**Spec:** `docs/superpowers/specs/2026-12-03-auth-design.md` (approved 2026-12-03), as amended by
`docs/superpowers/specs/2026-12-03-gateway-design.md` §5.2 and §5.4:
- no back-channel logout URL;
- services use the internal `jwk-set-uri`;
- Keycloak's public host goes behind the gateway as the auth host (`GO-LIVE.md`).

Read the auth spec in full first. §N below means a section of the auth spec unless it says
"guide §N".

**Not in this plan (another plan, in parallel):** auth spec §5.2:
- the kit's roles claim path and case rule, with its tests on both stacks;
- the §6 "Security" wording that `aud` names the system;
- D4's audience wording;
- the RULES lines for the claim path, the case rule and "a token's audience names the system".

This plan writes guide §6 only as a NEW subsection and appends rule lines at the end of
`### Rules`. It edits no existing §6 line.

## Global Constraints

**Names and secrets**
- Never write any employer, company, client or office product name into any file. Keycloak,
  Firebase and Google are the products the spec names. Use example hosts only (`*.example`,
  `com.example.*`).
- Secrets never go in git, in `overlay.env`, in a realm file or in a command line. This covers the
  admin password, the test user's password, client secrets and the service-account key.
  - They come from the environment.
  - They reach `curl` through a config file read from stdin (`curl -K -`, `--data-urlencode
    name@-`).
  - They reach `kcadm` through `KC_CLI_PASSWORD` or a JSON body on stdin (`-f -`).

**Overlay behaviour**
- Idempotent: every object is looked up by name, and a second run prints `overlay: 0 changes`.
- Merge, never replace. On an existing client:
  - the overlay adds redirect URIs, post-logout URIs and default scopes to the existing lists, and
    removes nothing;
  - it enforces only the security fields: client type, PKCE S256, standard flow on, and direct
    grants, implicit and service accounts off;
  - it reports each field it changes.
- Raise, never lower:
  - Access token lifespan: 300 s, or the realm's own value when shorter.
  - Refresh tokens: `revokeRefreshToken=true`, `refreshTokenMaxReuse=0`.
  - Brute-force detection:
    - when it is already on, every lockout field stays as the realm sets it, and the overlay
      reports it as kept;
    - when it is off, the overlay turns it on with `permanentLockout=false`, `failureFactor=5`,
      `waitIncrementSeconds=60` and `maxFailureWaitSeconds=900`.
  - Password policy: `length(12) and notUsername and notEmail and passwordHistory(3)`, set only
    when the realm has none.
- `basic` and `roles` are realm default scopes. They are also default scopes of the gateway,
  mobile and test clients, alongside `<SYSTEM_AUDIENCE>-audience`.
- The audience scope is `<SYSTEM_AUDIENCE>-audience`, with mapper `oidc-audience-mapper`,
  `included.custom.audience=<SYSTEM_AUDIENCE>`, `access.token.claim=true`,
  `introspection.token.claim=true` and `id.token.claim=false`.
- Gateway client:
  - confidential, standard flow on, and direct grants, implicit and service accounts off;
  - `pkce.code.challenge.method=S256`;
  - redirect URI `<GATEWAY_BASE_URL>/login/oauth2/code/keycloak`;
  - post-logout redirect `<GATEWAY_BASE_URL>/` (attribute `post.logout.redirect.uris`, entries
    separated by `##`);
  - **no back-channel logout URL**.
- Mobile client:
  - public, standard flow on, PKCE S256, and direct grants and implicit off;
  - redirect URIs from `MOBILE_REDIRECT_URIS`;
  - no web origins on create.
- One realm serves one system. The overlay refuses a realm that holds a client scope named
  `*-audience` other than `<SYSTEM_AUDIENCE>-audience`, before any change.
- Never touched: flows, theme, identity providers, federation, events, User Profile, SSO and
  offline-session lifetimes, and the instance.

**Test client** (`--test-client`, dev and staging only)
- The client is `<SYSTEM_AUDIENCE>-conformance`:
  - confidential, direct grants on, standard flow off;
  - default scopes: audience, `basic` and `roles`;
  - `authenticationFlowBindingOverrides.direct_grant` = the id of the realm's built-in flow with
    alias `direct grant`.
- The test user is `TEST_USERNAME` (default `conformance-user`):
  - first name `Conformance`, last name `Check`, email `<TEST_USERNAME>@<SYSTEM_AUDIENCE>.invalid`
    with `emailVerified=true`;
  - every `TEST_USER_ATTRIBUTES` pair (`key=value,key=value`);
  - no required actions, and realm role `TEST_ROLE` (default: the first of `ROLES`);
  - a password from `TEST_USER_PASSWORD`, set when the user is created (a password cannot be read
    back, so later runs do not touch it).
- `ENVIRONMENT=prod` with `--test-client` is refused before any call (exit 2).
- `--remove-test-client` deletes only the client and the user. It is allowed in every environment.

**Output contract** (the build script greps these exact shapes)
- The overlay prints one line per action:
  - `created <kind> <name>`;
  - `changed <kind> <name>: <field> <old> -> <new>`;
  - `added <kind> <name>: <list> <value>`;
  - `removed <kind> <name>`;
  - `kept <kind> <name>: <what> (<reason>)`.
- It then prints the client-secret hint line, and last `overlay: <n> changes`. `n` counts
  created, changed, added and removed lines; kept lines are not changes.
- Exit codes: 0 done. 1 `FAIL overlay: <reason>` (an unreachable server, a missing realm, another
  system's audience, or a failed `kcadm` call naming its step). 2 usage or a refusal of the input
  (bad or secret key in the env file, prod with `--test-client`, a missing variable).
- `conformance.sh` prints `ok   <check>` or `FAIL <check>: <detail>` per check, then
  `conformance: <p> passed, <f> failed`. It exits 0 when all pass, 1 when any fails, and 2 for a
  usage error or a refusal. Check names:
  - configuration: `discovery`, `key-set`, `roles-exist`, `audience-scope`,
    `audience-scope-default-gateway`, `audience-scope-default-mobile`, `realm-default-scopes`,
    `gateway-client`, `mobile-client`, `token-lifespan`, `refresh-rotation`, `brute-force`;
  - tokens: `token-sub`, `token-aud`, `token-roles`, `token-lifetime`, `introspection-active`,
    `introspection-claims`, `introspection-after-logout`;
  - Firebase: `firebase-discovery`, `firebase-iss`, `firebase-aud`, `firebase-sub`,
    `firebase-roles`.

**`overlay.env`**
- The file contains `KEY=value` lines, `#` comments and blank lines.
- It is never `source`d: a parser reads it. `\r` is stripped, and values are trimmed.
- Allowed keys:
  - `KC_URL`, `KC_REALM` and `KC_ADMIN_REALM` (default: `KC_REALM`);
  - `SYSTEM_AUDIENCE` and `ROLES`;
  - `GATEWAY_CLIENT_ID` and `GATEWAY_BASE_URL`;
  - `MOBILE_CLIENT_ID` and `MOBILE_REDIRECT_URIS`;
  - `ENVIRONMENT`;
  - `TEST_USERNAME`, `TEST_ROLE` and `TEST_USER_ATTRIBUTES`.
- Refused keys (exit 2, naming the key): `KC_ADMIN_USER`, `KC_ADMIN_PASSWORD`,
  `TEST_USER_PASSWORD`, any key containing `PASSWORD` or `SECRET`, and any other unknown key.
- A variable already set in the environment wins over the file.
- `ROLES`, `MOBILE_REDIRECT_URIS` and `TEST_USER_ATTRIBUTES` are comma lists, trimmed.
  `ROLES` and `TEST_ROLE` are lower-cased.
- `ENVIRONMENT` must be `dev`, `staging` or `prod`. `SYSTEM_AUDIENCE` must match `^[a-z][a-z0-9-]*$`.

**Shell**
- Bash 3.2 compatible (macOS `/bin/bash`): no `declare -A`, `mapfile`, `${x,,}` or `|&`. Use BSD-
  and GNU-compatible tools only, as in `scripts/build-sample.sh`.
- Every script starts with `#!/usr/bin/env bash` and `set -u -o pipefail`, has a usage header in
  the `build-sample.sh` style, and is executable.
- Every script is `shellcheck -x` clean. `check-skill.sh platform` runs shellcheck when it is on
  PATH and prints a `note` line when it is not. The repo has no bats, so no bats tests: the build
  script is the integration test.
- JWT payloads are decoded with `jq` (`@base64d` after URL-safe translation and padding), never
  with `base64` flags that differ between BSD and GNU.

**Other**
- The Firebase role tool is Java 25, Gradle 9.9.2 through its own committed wrapper, and
  `firebase-admin` 9.12.0. Versions are in `roles-tool/gradle/libs.versions.toml` (guide §2, P4).
- Never open anything under `tests/behaviour/`.
- Work on branch `feat/auth-providers`, created from `docs/platform-designs`. No push. Commit
  messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **The Keycloak team's gateway client already exists**, with its own redirect URI, a custom
   attribute and direct grants on. After the overlay:
   - its URI and attribute are still there;
   - ours is added;
   - direct grants are off and reported as `changed`;
   - a second run reports 0 changes.

   (Task 4, the `team-gateway-client` step.)
2. **A secret written into `overlay.env`** (`KC_ADMIN_PASSWORD=…`, `GATEWAY_CLIENT_SECRET=…`) is
   refused, naming the key, before any call, and its value is never echoed (Task 3,
   `refuse-secret-in-env`).
3. **`ROLES` typed with spaces and capitals** (`" Patient , doctor,admin"`) against a realm that
   already has `Patient`:
   - no `patient` duplicate is created;
   - `Patient` is reported as kept;
   - a re-run reports 0 changes.

   (Task 3, `run-1` and `run-2`.)
4. **Keycloak unreachable** (wrong `KC_URL`, server down) ends with exit 1 and
   `FAIL overlay: cannot sign in …`. It never ends with a misleading `overlay: 0 changes`
   (Task 3, `refuse-unreachable`).
5. **`roles-tool set` on a user who already has other custom claims** keeps those claims: Firebase
   replaces the whole claims map, so a naive write would delete them (Task 9,
   `setKeepsOtherClaims`).

---

### Task 1: `check-skill.sh`: allow Keycloak, and a `platform` part

**Files:**
- Modify: `scripts/check-skill.sh`:
  - `check_names` pattern: remove `keycloak|`. The approved spec ships `platform/keycloak/`;
    Keycloak is an open-source product, not an employer name.
  - Add the section `# --- platform ---` with `PLATFORM_FILES` (empty here; each later task
    appends its paths, relative to `$S/platform`) and `check_platform`.
  - Dispatch: add `platform` to the `case`, to `all` (after `hygiene`) and to the usage line.

**Interfaces (Produces):** `check_platform`. Later tasks extend it only by appending to
`PLATFORM_FILES` and to the guide, skill and decisions assertions added in Task 10.

`check_platform` checks:
- Every path in `PLATFORM_FILES` exists.
- For every `*.sh` under `$S/platform` and `scripts/build-keycloak-overlay.sh` (when it exists):
  - it is executable;
  - its first line is `#!/usr/bin/env bash`;
  - it contains `set -u -o pipefail`;
  - `bash -n` passes;
  - `shellcheck -x` passes when `command -v shellcheck` succeeds. Otherwise it prints
    `note platform: shellcheck not on PATH; scripts not linted`.
- No file under `$S/platform` contains `BEGIN PRIVATE KEY`, `BEGIN RSA PRIVATE KEY` or
  `"private_key"` (skip `build/`, `.gradle/` and `bin/`).
- No `*.env` or `*.env.example` file under `$S/platform` has a key matching
  `PASSWORD|SECRET|KC_ADMIN_USER`.

- [ ] **Step 1:** Run `bash scripts/check-skill.sh platform`.
  Expected: `unknown part: platform`, exit 2.
- [ ] **Step 2:** Implement the changes above.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh platform` and `bash scripts/check-skill.sh all`.
  Expected:
  - `ok   platform` (plus the `note` line where shellcheck is absent);
  - every other part `ok`, as before.
- [ ] **Step 4:** Commit:

```bash
git add scripts/check-skill.sh
git commit -m "test(skill): check-skill platform part; Keycloak is no longer a banned name" \
  -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 2: The local Keycloak and the integration harness

**Files:**
- Create: `skills/elioo-java-style/platform/keycloak/compose.yml`.
  - `name: elioo-keycloak`, so the network is `elioo-keycloak_default`.
  - A header comment in the kit compose style: what it is, local only, the commands.
  - Service `postgres`:
    - `postgres:17-alpine`;
    - database, user and password `keycloak` (comment: local only);
    - a `pg_isready` healthcheck.
  - Service `keycloak`:
    - `image: ${KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.8.2}`, with a comment that any base
      image, the Keycloak team's included, replaces it through this one variable;
    - `command: ["start-dev", "--import-realm"]`;
    - `KC_DB=postgres`, plus `KC_DB_URL`, `KC_DB_USERNAME` and `KC_DB_PASSWORD`;
    - `KC_BOOTSTRAP_ADMIN_USERNAME=admin` and `KC_BOOTSTRAP_ADMIN_PASSWORD=admin` (local only);
    - `KC_HEALTH_ENABLED=true`;
    - volume `./realms:/opt/keycloak/data/import:ro`;
    - port `${KEYCLOAK_PORT:-18080}:8080`;
    - `depends_on` postgres healthy.
  - The `keycloak` healthcheck (the image has no curl):
    - `bash -c "exec 3<>/dev/tcp/localhost/9000 && printf 'GET /health/ready HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n' >&3 && grep -q '200 OK' <&3"`;
    - `start_period: 60s`, `interval: 5s`, `retries: 30`.
- Create: `skills/elioo-java-style/platform/keycloak/realms/demo-realm.json`:
  `{"realm": "demo", "enabled": true}`, the starter realm.
- Create: `skills/elioo-java-style/platform/keycloak/demo.env`. These are the demo system's overlay
  values; it holds no secrets:
  - `KC_URL=http://keycloak:8080`, `KC_REALM=demo`, `KC_ADMIN_REALM=master`;
  - `SYSTEM_AUDIENCE=demo-api`, `ROLES=patient,doctor,admin`;
  - `GATEWAY_CLIENT_ID=demo-gateway`, `GATEWAY_BASE_URL=http://localhost:8080`;
  - `MOBILE_CLIENT_ID=demo-mobile`, `MOBILE_REDIRECT_URIS=com.example.demo:/oauth2redirect`;
  - `ENVIRONMENT=dev`;
  - `TEST_ROLE=doctor`, `TEST_USER_ATTRIBUTES=mobile=01700000000`.
- Create: `scripts/build-keycloak-overlay.sh`, the harness.
  - Header: purpose and usage `bash scripts/build-keycloak-overlay.sh [--keep]`, where `--keep`
    leaves the stack up for debugging.
  - Logs go to `build/keycloak-logs/<step>.log`.
  - It needs Docker with Compose v2, `curl` and `jq`.
  - Exit 0 on success. Otherwise it prints `FAIL keycloak: <reason>` and the log path, and
    exits 1.
- Modify: `scripts/check-skill.sh`. Append `keycloak/compose.yml`, `keycloak/realms/demo-realm.json`
  and `keycloak/demo.env` to `PLATFORM_FILES`.

**Interfaces (Produces, inside `build-keycloak-overlay.sh`; later tasks add steps only):**

```bash
KC_DIR=skills/elioo-java-style/platform/keycloak; PORT=${KEYCLOAK_PORT:-18080}; NET=elioo-keycloak_default
compose ARGS...                      # docker compose -f "$KC_DIR/compose.yml" ARGS
pass STEP [DETAIL]                   # prints "ok   keycloak STEP[ (DETAIL)]"
fail REASON                          # prints "FAIL keycloak: REASON" and the log dir; exit 1 (trap runs down -v)
admin_api METHOD PATH [JSON_FILE]    # master admin token (admin/admin, admin-cli) cached per run; prints the body; fails on HTTP >= 400
expect_admin PATH JQ_FILTER WHAT     # admin_api GET PATH | jq -e JQ_FILTER, else fail "WHAT"
run_overlay STEP EXIT [VAR=val ...] -- [overlay args]
    # env KC_URL=http://keycloak:8080 KC_DOCKER_NETWORK=$NET KC_ADMIN_USER=admin KC_ADMIN_PASSWORD=admin
    #     TEST_USER_PASSWORD=$TEST_PW VAR=val... bash $KC_DIR/apply-overlay.sh --env $KC_DIR/demo.env ARGS
    # output to $LOGS/STEP.log; fail unless the exit code is EXIT
run_conformance STEP EXIT [VAR=val ...] -- [conformance args]   # same, with KC_URL=http://localhost:$PORT
expect_line STEP REGEX / expect_no_line STEP REGEX               # grep -E on $LOGS/STEP.log, else fail naming STEP and REGEX
```

`TEST_PW` is generated once per run as `$(openssl rand -hex 12)`. The trap on EXIT runs
`compose down -v` unless `--keep` is given.

- [ ] **Step 1: Write the harness's first step.** The script runs `compose up -d --wait
  --wait-timeout 240 postgres keycloak`, then asserts
  `curl -fsS localhost:$PORT/realms/demo/.well-known/openid-configuration | jq -e .issuer`,
  then `pass up "realm demo"`. Then it tears down.
- [ ] **Step 2:** Run `bash scripts/build-keycloak-overlay.sh` before `compose.yml` exists.
  Expected: `FAIL keycloak: …` naming the missing compose file.
- [ ] **Step 3:** Create `compose.yml`, `realms/demo-realm.json`, `demo.env` and the
  `PLATFORM_FILES` lines.
- [ ] **Step 4:** Run `bash scripts/build-keycloak-overlay.sh`.
  Expected: `ok   keycloak up (realm demo)`, exit 0, and `docker ps` shows no `elioo-keycloak`
  container afterwards. Run `bash scripts/check-skill.sh platform`. Expected: `ok   platform`.
- [ ] **Step 5:** Commit `feat(platform): local Keycloak 26.8.2 with a starter realm; integration harness`.

### Task 3: `apply-overlay.sh`: loader, preflight, audience scope, roles, default scopes

**Files:**
- Create: `skills/elioo-java-style/platform/keycloak/overlay-lib.sh`. It is sourced and not
  executable, and starts with a `# shellcheck shell=bash` line.
- Create: `skills/elioo-java-style/platform/keycloak/apply-overlay.sh` (executable).
- Create: `skills/elioo-java-style/platform/keycloak/overlay.env.example`:
  - every allowed key, with the spec §5.3 example values (`https://auth.dev.example`, `health`,
    `health-api`, `patient,doctor,admin`, `health-gateway`, `https://app.dev.example`,
    `health-mobile`, `com.example.health:/oauth2redirect`, `dev`) and
    `TEST_USER_ATTRIBUTES=mobile=01700000000`;
  - one comment per key;
  - a header listing the environment-only variables: `KC_ADMIN_USER`, `KC_ADMIN_PASSWORD`,
    `TEST_USER_PASSWORD`, `KCADM`, `KC_DOCKER_NETWORK` and `KEYCLOAK_IMAGE`.
- Create: `tests/keycloak/realm-other.json`: realm `demo-other`, enabled, with `clientScopes`
  `[{"name": "other-api-audience", "protocol": "openid-connect"}]`.
- Modify: `scripts/build-keycloak-overlay.sh` (new steps), and `PLATFORM_FILES` (the three
  platform files).

**Interfaces (Produces):**

```bash
# overlay-lib.sh
load_overlay_env FILE            # parse per Global Constraints; exit 2 "FAIL <prog>: <FILE>: key KEY …" on a refused key
require_vars VAR...              # exit 2 "FAIL <prog>: VAR is not set" for the first empty one
split_list STRING                # one trimmed, non-empty item per line
lower STRING                     # tr '[:upper:]' '[:lower:]'
die CODE MESSAGE                 # prints "FAIL <prog>: MESSAGE" to stdout, exits CODE (<prog> = overlay | conformance)

# apply-overlay.sh
# usage: apply-overlay.sh [--env FILE] [--test-client | --remove-test-client]   (default FILE ./overlay.env)
kc ARGS...                       # "$KCADM" ARGS --config "$WORK/kcadm.config" when KCADM is set; else
                                 # docker run --rm -i --user "$(id -u):$(id -g)" ${KC_DOCKER_NETWORK:+--network "$KC_DOCKER_NETWORK"}
                                 #   -e KC_CLI_PASSWORD -v "$WORK:/work" --entrypoint /opt/keycloak/bin/kcadm.sh
                                 #   "${KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.8.2}" ARGS --config /work/kcadm.config
                                 # WORK = mktemp -d, chmod 700, removed on EXIT
created KIND NAME / changed KIND NAME FIELD OLD NEW / added KIND NAME LIST VALUE / removed KIND NAME / kept KIND NAME WHAT REASON
                                 # print the contract lines; all but kept increment CHANGES (never called inside $(…))
scope_id NAME                    # id of the client scope NAME in KC_REALM, empty if none
ensure_audience_scope; ensure_realm_default_scopes; ensure_roles
```

**Preflight, in order:**
1. arguments;
2. `load_overlay_env`;
3. `require_vars` for the nine spec keys, then `KC_ADMIN_USER` and `KC_ADMIN_PASSWORD`;
4. value checks (`ENVIRONMENT`, `SYSTEM_AUDIENCE`, and `http://` or `https://` on the URLs);
5. the prod and `--test-client` refusal (Task 6 adds the flag; the check lives here);
6. `kc config credentials --server "$KC_URL" --realm "$KC_ADMIN_REALM" --user "$KC_ADMIN_USER"`,
   with `KC_CLI_PASSWORD` exported. On failure it exits 1:
   `FAIL overlay: cannot sign in to $KC_URL (admin realm $KC_ADMIN_REALM)`;
7. `kc get realms/$KC_REALM`. When not found, it exits 1: `FAIL overlay: realm '$KC_REALM' not found
   at $KC_URL; the Keycloak team creates it`;
8. the other-system refusal. It exits 1: `FAIL overlay: realm '$KC_REALM' holds another system's
   audience scope '<name>'; one realm serves one system`.

**Then, in order:**
- `ensure_audience_scope`: create the scope, or update its mapper config to the Global Constraints
  values (reported as `changed`).
- `ensure_realm_default_scopes`: `basic`, `roles` and the audience scope go into
  `default-default-client-scopes` (`added realm <r>: default scope <name>`). When `basic` or
  `roles` does not exist at all, it exits 1, naming it.
- `ensure_roles`: roles are compared regardless of case. An existing match in another case is
  reported as `kept role <Existing> (matches <wanted> regardless of case)`.
- The secret hint and the `overlay: <n> changes` line.

Any failed `kc` call after sign-in exits 1: `FAIL overlay: <step>: kcadm exited <code>`.

- [ ] **Step 1: Add the harness steps** (after `up`, before teardown):
  - `team-realm`: `admin_api POST /admin/realms/demo/roles` with `{"name": "Patient"}`, and
    `admin_api POST /admin/realms` with `tests/keycloak/realm-other.json`.
  - `refuse-unreachable`: `run_overlay refuse-unreachable 1 KC_URL=http://127.0.0.1:9 KC_DOCKER_NETWORK= --`,
    then `expect_line … '^FAIL overlay: cannot sign in to http://127.0.0.1:9'` and
    `expect_no_line … '^overlay: '`. This is Review Focus 4.
  - `refuse-missing-realm`: `KC_REALM=nope`, exit 1, `expect_line … "realm 'nope' not found"`.
  - `refuse-secret-in-env`: `$LOGS/secret.env` is `demo.env` plus `KC_ADMIN_PASSWORD=hunter2hunter2`.
    Run with `--env` on it: exit 2, `expect_line … 'KC_ADMIN_PASSWORD'` and
    `expect_no_line … 'hunter2'`. Do the same with `GATEWAY_CLIENT_SECRET=x`. This is Review
    Focus 2.
  - `refuse-other-system`: `KC_REALM=demo-other`, exit 1, `expect_line … "'other-api-audience'"`.
    Then `expect_admin /admin/realms/demo-other/roles 'map(.name) | index("doctor") == null' "demo-other was changed"`.
  - `run-1`: `ROLES=" Patient , doctor,admin"`, exit 0.
    - `expect_line … '^overlay: [1-9][0-9]* changes$'`;
    - `expect_line … '^kept role Patient \(matches patient regardless of case\)$'`;
    - `expect_line … '^created client-scope demo-api-audience$'`.
  - `run-2`: the same `ROLES`, exit 0, `expect_line … '^overlay: 0 changes$'`. This is Review
    Focus 3.
  - `crlf`: a CRLF copy of `demo.env` (`sed 's/$/\r/'`) with the same `ROLES`, exit 0,
    `'^overlay: 0 changes$'`.
  - `realm-state`:
    - `expect_admin /admin/realms/demo/roles 'map(.name) | (index("doctor") != null and index("admin") != null and index("patient") == null)' …`;
    - `expect_admin /admin/realms/demo/default-default-client-scopes 'map(.name) | (index("basic") != null and index("roles") != null and index("demo-api-audience") != null)' …`;
    - the audience scope's mapper has `config["included.custom.audience"] == "demo-api"` and
      `config["introspection.token.claim"] == "true"`.
- [ ] **Step 2:** Run `bash scripts/build-keycloak-overlay.sh`.
  Expected: `FAIL keycloak: …refuse-unreachable…` (no `apply-overlay.sh` yet).
- [ ] **Step 3:** Implement `overlay-lib.sh`, `apply-overlay.sh` (preflight, the three `ensure_*`
  functions and the summary), `overlay.env.example` and the fixture.
- [ ] **Step 4:** Run `bash scripts/build-keycloak-overlay.sh`.
  Expected: one `ok   keycloak <step>` line per step above, exit 0. Run
  `bash scripts/check-skill.sh platform`. Expected: `ok   platform`.
- [ ] **Step 5:** Commit `feat(platform): Keycloak overlay — preflight refusals, audience scope, roles, default scopes`.

### Task 4: The gateway and mobile clients, merged and never replaced

**Files:**
- Modify: `skills/elioo-java-style/platform/keycloak/apply-overlay.sh`. Add
  `ensure_gateway_client` and `ensure_mobile_client`, which run after `ensure_roles`. Both use one
  `merge_client CLIENT_ID DESIRED_JSON URIS_JSON POST_LOGOUT_JSON`.
- Create: `tests/keycloak/team-gateway-client.json`:
  - `clientId` `demo-gateway`, confidential;
  - `directAccessGrantsEnabled: true`;
  - `redirectUris: ["https://team.example/callback"]`;
  - `attributes: {"team.marker": "kept"}`.
- Modify: `scripts/build-keycloak-overlay.sh`.

**Interfaces (Produces):** `client_uuid CLIENT_ID` (empty if none) and
`ensure_client_default_scopes CLIENT_UUID CLIENT_ID SCOPE_NAME...`. Task 6 reuses both.

`merge_client` behaviour:
- When the client is missing: create it with the full desired representation (Global
  Constraints), then print `created client <id>`.
- When it exists:
  - for each enforced field that differs (`publicClient`, `standardFlowEnabled`,
    `directAccessGrantsEnabled`, `implicitFlowEnabled`, `serviceAccountsEnabled`,
    `attributes."pkce.code.challenge.method"`), print `changed client <id>: <field> <old> -> <new>`;
  - for each missing redirect or post-logout URI, print `added client <id>: redirectUris <uri>`;
  - send one `kc update clients/<uuid> -f -` carrying only the fields that changed. kcadm `update`
    merges with the stored client, so nothing else is touched.
- Default client scopes: the audience scope, `basic` and `roles`. Each missing one is added
  (`added client <id>: default scope <name>`).
- Never sends `webOrigins`, `backchannel.logout.url` or any other field for an existing client.
- After the gateway client, print once: `secret: read it in the admin console (Clients ›
  <GATEWAY_CLIENT_ID> › Credentials) or with kcadm get clients/<uuid>/client-secret; it goes into
  the gateway's secret store, never into a file in git`.

- [ ] **Step 1: Add the harness steps.**
  - `team-realm`: also `admin_api POST /admin/realms/demo/clients` with the fixture, before
    `run-1`.
  - `run-1` adds:
    - `expect_line … '^changed client demo-gateway: directAccessGrantsEnabled true -> false$'`;
    - `expect_line … '^added client demo-gateway: redirectUris http://localhost:8080/login/oauth2/code/keycloak$'`;
    - `expect_line … '^created client demo-mobile$'`.
  - `team-gateway-client`: on the stored client, check with
    `expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" '.[0] | …'`:
    - `redirectUris` holds both URIs;
    - `attributes["team.marker"] == "kept"`;
    - `attributes["pkce.code.challenge.method"] == "S256"`;
    - `attributes["post.logout.redirect.uris"]` contains `http://localhost:8080/`;
    - `(attributes["backchannel.logout.url"] // "") == ""`;
    - `publicClient == false` and `directAccessGrantsEnabled == false`.

    This is Review Focus 1.
  - `mobile-client`: `demo-mobile` has `publicClient == true`, `standardFlowEnabled == true`,
    PKCE `S256`, `directAccessGrantsEnabled == false`, `implicitFlowEnabled == false`, and
    `redirectUris == ["com.example.demo:/oauth2redirect"]`. Its default client scopes include
    `demo-api-audience`, `basic` and `roles`, and so do the gateway's.
  - `run-2` still expects `'^overlay: 0 changes$'`.
- [ ] **Step 2:** Run the build. Expected: `FAIL keycloak: …` on the first new `run-1` line.
- [ ] **Step 3:** Implement the two clients.
- [ ] **Step 4:** Run the build. Expected: all steps `ok`, exit 0.
- [ ] **Step 5:** Commit `feat(platform): overlay merges the gateway and mobile clients, enforcing only security fields`.

### Task 5: Realm security settings, raised and never lowered

**Files:**
- Modify: `apply-overlay.sh`. Add `ensure_realm_security`, which runs after the clients, reads
  `kc get realms/$KC_REALM` once, and sends one `kc update realms/$KC_REALM -f -` with only the
  fields it raises.
- Create: `tests/keycloak/realm-strict.json`: realm `demo-strict`, enabled, with:
  - `accessTokenLifespan: 120`;
  - `revokeRefreshToken: false`;
  - `bruteForceProtected: true`, `permanentLockout: false`, `failureFactor: 3`,
    `waitIncrementSeconds: 120`, `maxFailureWaitSeconds: 1800`;
  - `passwordPolicy: "length(16)"`.
- Modify: `scripts/build-keycloak-overlay.sh`.

Lines it prints (exact):
- `changed realm <r>: accessTokenLifespan <old> -> 300` when the old value is above 300.
  `kept realm <r>: accessTokenLifespan <v> (stricter than 300)` when it is below.
- `changed realm <r>: revokeRefreshToken false -> true` and
  `changed realm <r>: refreshTokenMaxReuse <n> -> 0`.
- When brute-force detection is on:
  `kept realm <r>: brute-force detection (as the realm sets it: failureFactor <f>, waitIncrementSeconds <w>, maxFailureWaitSeconds <m>)`.
  When it is off, one `changed` line per field the overlay sets.
- `changed realm <r>: passwordPolicy (none) -> length(12) and notUsername and notEmail and passwordHistory(3)`,
  or `kept realm <r>: passwordPolicy <p> (the realm's own)`.

- [ ] **Step 1: Add the harness steps.**
  - `team-realm` also posts `realm-strict.json`.
  - `run-1` (demo) adds the lines below. Keycloak's default lifespan is already 300, so `demo`
    prints no lifespan line:
    - `'^changed realm demo: revokeRefreshToken false -> true$'`;
    - `'^changed realm demo: bruteForceProtected false -> true$'`;
    - `'^changed realm demo: failureFactor [0-9]+ -> 5$'`;
    - `'^changed realm demo: passwordPolicy \(none\) -> length\(12\) and notUsername and notEmail and passwordHistory\(3\)$'`.
  - `realm-security`: `expect_admin /admin/realms/demo` with `.accessTokenLifespan <= 300`,
    `.revokeRefreshToken == true`, `.refreshTokenMaxReuse == 0`, `.bruteForceProtected == true`,
    `.failureFactor == 5`, `.waitIncrementSeconds == 60` and `.maxFailureWaitSeconds == 900`.
  - `strict-1`: `run_overlay strict-1 0 KC_REALM=demo-strict SYSTEM_AUDIENCE=strict-api GATEWAY_CLIENT_ID=strict-gateway MOBILE_CLIENT_ID=strict-mobile --`.
    - `expect_line … '^kept realm demo-strict: accessTokenLifespan 120 \(stricter than 300\)$'`;
    - `expect_line … '^kept realm demo-strict: brute-force detection \(as the realm sets it: failureFactor 3, waitIncrementSeconds 120, maxFailureWaitSeconds 1800\)$'`;
    - `expect_line … '^kept realm demo-strict: passwordPolicy length\(16\) \(the realm.s own\)$'`;
    - `expect_line … '^changed realm demo-strict: revokeRefreshToken false -> true$'`.
  - `strict-state`: `/admin/realms/demo-strict` still has `accessTokenLifespan == 120`,
    `failureFactor == 3`, `waitIncrementSeconds == 120`, `maxFailureWaitSeconds == 1800` and
    `passwordPolicy == "length(16)"`.
  - `strict-2`: the same command, `'^overlay: 0 changes$'`.
- [ ] **Step 2:** Run the build. Expected: FAIL on the first new line.
- [ ] **Step 3:** Implement `ensure_realm_security`.
- [ ] **Step 4:** Run the build. Expected: all `ok`.
- [ ] **Step 5:** Commit `feat(platform): overlay raises realm security settings and never lowers them`.

### Task 6: The test client and user, and the compose one-shot

**Files:**
- Modify: `apply-overlay.sh`.
  - `--test-client` runs the whole overlay, then `ensure_test_client` and `ensure_test_user`.
  - `--remove-test-client` runs only `remove_test_client`, after the preflight.
  - The prod refusal: `ENVIRONMENT=prod` with `--test-client` exits 2, `FAIL overlay: --test-client
    is refused when ENVIRONMENT=prod`, before sign-in. It also requires `TEST_USER_PASSWORD`
    (exit 2 when unset).
- Modify: `compose.yml`. Add service `overlay`:
  - `profiles: ["overlay"]`, `depends_on` keycloak healthy;
  - `build.dockerfile_inline`:
    - a `registry.access.redhat.com/ubi9` stage that runs
      `dnf install --installroot /mnt/rootfs jq --releasever 9 --setopt install_weak_deps=false --nodocs -y`;
    - then `FROM quay.io/keycloak/keycloak:26.8.2` with `COPY --from=<stage> /mnt/rootfs /`.

    This is Keycloak's documented way to add a package to its image. Pin the ubi9 tag to the
    release `/etc/redhat-release` shows inside the Keycloak image, with that reason in a comment.
    The one-shot always uses the stock image for `kcadm`, whatever `KEYCLOAK_IMAGE` runs the
    server.
  - environment:
    - `KCADM=/opt/keycloak/bin/kcadm.sh`;
    - `KC_URL=http://keycloak:8080`;
    - `KC_ADMIN_USER=admin` and `KC_ADMIN_PASSWORD=admin` (local only);
    - `TEST_USER_PASSWORD: ${TEST_USER_PASSWORD:-}`;
  - volume `./:/overlay:ro`;
  - `entrypoint: ["/bin/bash", "/overlay/apply-overlay.sh", "--env", "/overlay/demo.env", "--test-client"]`.
- Modify: `scripts/build-keycloak-overlay.sh`.

**Interfaces:**
- Consumes: Task 4's `client_uuid` and `ensure_client_default_scopes`, and Task 3's `split_list`.
- Produces, for Task 8: the test client is `<SYSTEM_AUDIENCE>-conformance`, and the test user is
  `TEST_USERNAME`, with role `TEST_ROLE`.

What the two functions do:
- The test client follows the Global Constraints.
  - The flow id comes from `kc get authentication/flows -r $KC_REALM`, filtered with
    `jq '.[] | select(.alias == "direct grant" and .builtIn) | .id'`.
  - When no such flow exists, it exits 1, naming it.
  - The realm's own flow bindings (`directGrantFlow` and the others) are never read or written.
- The test user:
  - is looked up with `kc get users -r R -q username=<u> -q exact=true`;
  - is created with the full representation (attributes as `{"mobile": ["01700000000"]}`);
  - gets its password through `kc update users/<id>/reset-password -r R -f -` (stdin JSON,
    `temporary: false`), on creation only;
  - gets its role with `kc add-roles -r R --uusername <u> --rolename <TEST_ROLE>` when missing.
- On an existing user, the function enforces `enabled`, `emailVerified`, the empty required
  actions and the attributes, and reports each change.
- `remove_test_client` prints `removed client <id>` and `removed user <u>` for what existed.

- [ ] **Step 1: Add the harness steps.**
  - `team-realm` also adds a required `mobile` attribute to the User Profile of `demo`:
    - `admin_api GET /admin/realms/demo/users/profile`;
    - `jq '.attributes += [{"name": "mobile", "displayName": "Mobile", "required": {"roles": ["user"]}, "permissions": {"view": ["admin", "user"], "edit": ["admin", "user"]}}]'`;
    - `admin_api PUT` with the result.

    This simulates a team realm that a bare test user would fail on.
  - `refuse-prod-test-client`: `run_overlay … 2 ENVIRONMENT=prod KC_URL=http://127.0.0.1:9 -- --test-client`,
    then `expect_line … 'refused when ENVIRONMENT=prod'` and `expect_no_line … 'cannot sign in'`.
    The refusal must come before any call.
  - `run-1` is replaced by the one-shot:
    `TEST_USER_PASSWORD=$TEST_PW compose --profile overlay run --rm --build overlay > $LOGS/run-1.log`,
    exit 0, with every `run-1` `expect_line` from Tasks 3–5 kept. It also expects
    `'^created client demo-api-conformance$'` and `'^created user conformance-user$'`.
  - `run-2`: `run_overlay run-2 0 ROLES=… -- --test-client` (the host `docker run` path),
    `'^overlay: 0 changes$'`.
  - `test-client-state`:
    - `demo-api-conformance` has `directAccessGrantsEnabled == true`, `standardFlowEnabled == false`,
      and an `authenticationFlowBindingOverrides.direct_grant` equal to the built-in `direct grant`
      flow's id;
    - `/admin/realms/demo` `.directGrantFlow == "direct grant"`, unchanged;
    - user `conformance-user` has `emailVerified == true`, `requiredActions == []`,
      `attributes.mobile == ["01700000000"]` and realm role `doctor`.
  - Task 8 adds `remove-test-client` (it needs the token checks first).
- [ ] **Step 2:** Run the build. Expected: FAIL at `refuse-prod-test-client` or `run-1`.
- [ ] **Step 3:** Implement the three functions and the compose service.
- [ ] **Step 4:** Run the build. Expected: all `ok`.
- [ ] **Step 5:** Commit `feat(platform): overlay --test-client with a flow override and a profile-complete user; compose one-shot`.

### Task 7: `conformance.sh`: the configuration level

**Files:**
- Create: `skills/elioo-java-style/platform/keycloak/conformance.sh` (executable). It sources
  `overlay-lib.sh`.
- Modify: `scripts/build-keycloak-overlay.sh`, and `PLATFORM_FILES` (`keycloak/conformance.sh`).

**Interfaces (Produces):**

```bash
# usage: conformance.sh [--env FILE] [--tokens]          configuration level; --tokens adds the token level
#        conformance.sh --firebase <project> --token <id-token>
check NAME CONDITION_EXIT DETAIL   # records and prints "ok   NAME" / "FAIL NAME: DETAIL"
admin_get PATH                     # admin token by password grant on $KC_ADMIN_REALM's admin-cli; secrets via curl -K -
jwt_payload TOKEN                  # prints the decoded payload JSON (jq @base64d after -_ -> +/ and = padding)
```

Configuration checks:
- `discovery`: `<KC_URL>/realms/<r>/.well-known/openid-configuration` answers 200 with an `issuer`.
- `key-set`: `jwks_uri` holds at least one key with `"alg": "RS256"`.
- `roles-exist`: every `ROLES` entry exists, compared regardless of case.
- `audience-scope`: `<aud>-audience` exists with `included.custom.audience == SYSTEM_AUDIENCE`.
- `audience-scope-default-gateway` and `audience-scope-default-mobile`: the scope is among the
  client's default client scopes.
- `realm-default-scopes`: `basic` and `roles` are realm default scopes.
- `gateway-client`: confidential, standard flow on, and direct grants and implicit off.
- `mobile-client`: public, `pkce.code.challenge.method == "S256"`, and direct grants and implicit
  off.
- `token-lifespan`: `accessTokenLifespan <= 300`.
- `refresh-rotation`: `revokeRefreshToken == true` and `refreshTokenMaxReuse == 0`.
- `brute-force`: `bruteForceProtected == true`.

- [ ] **Step 1: Add the harness steps.**
  - `conformance-config`:
    `run_conformance conformance-config 0 --` (demo); every configuration check name has an
    `ok   <name>` line, and `'^conformance: 12 passed, 0 failed$'`.
  - `conformance-strict`:
    `run_conformance … 0 KC_REALM=demo-strict SYSTEM_AUDIENCE=strict-api GATEWAY_CLIENT_ID=strict-gateway MOBILE_CLIENT_ID=strict-mobile ENVIRONMENT=prod --`.
    It passes: configuration is allowed in prod.
  - `conformance-detects`: set `directAccessGrantsEnabled=true` on `demo-mobile` through
    `admin_api PUT`, then:
    - `run_conformance … 1 --` with `expect_line … '^FAIL mobile-client: '`;
    - `run_overlay repair 0 --` with
      `'^changed client demo-mobile: directAccessGrantsEnabled true -> false$'`;
    - `run_conformance … 0 --`.
- [ ] **Step 2:** Run the build. Expected: FAIL at `conformance-config`.
- [ ] **Step 3:** Implement the configuration level.
- [ ] **Step 4:** Run the build. Expected: all `ok`.
- [ ] **Step 5:** Commit `feat(platform): conformance check, configuration level`.

### Task 8: Conformance token level, the Firebase mode, the Keycloak README and GO-LIVE

**Files:**
- Modify: `conformance.sh`.
  - `--tokens`: when `ENVIRONMENT=prod`, exit 2 with `FAIL conformance: the token level is refused
    when ENVIRONMENT=prod` before any call. It requires `TEST_USER_PASSWORD`.
  - `--firebase <project> --token <t>`: needs no env file.
- Create: `skills/elioo-java-style/platform/keycloak/README.md` and
  `skills/elioo-java-style/platform/keycloak/GO-LIVE.md`.
- Modify: `scripts/build-keycloak-overlay.sh`, and `PLATFORM_FILES` (`keycloak/apply-overlay.sh`,
  `keycloak/overlay-lib.sh`, `keycloak/overlay.env.example`, `keycloak/README.md`,
  `keycloak/GO-LIVE.md`).

Token checks:
1. Read the test client's secret and the gateway's secret through
   `admin_get clients/<uuid>/client-secret`.
2. Sign the test user in: a password grant on `<SYSTEM_AUDIENCE>-conformance` with
   `scope=openid`. The secrets and the password go through `curl -K -`.
3. Check:
   - `token-sub`: `sub` is present and not empty.
   - `token-aud`: `aud` (a string or a list) contains `SYSTEM_AUDIENCE`.
   - `token-roles`: `realm_access.roles` holds `TEST_ROLE`, compared regardless of case.
   - `token-lifetime`: `exp - iat <= 300`.
   - `introspection-active`: introspection with the gateway client answers `active == true`.
   - `introspection-claims`: the same answer carries the audience and `TEST_ROLE` in
     `realm_access.roles`.
   - `introspection-after-logout`: after `POST /admin/realms/<r>/users/<id>/logout`, introspection
     says `active == false`.

Firebase checks, on the payload of `--token`:
- `firebase-discovery`: `https://securetoken.google.com/<project>/.well-known/openid-configuration`
  answers 200.
- `firebase-iss`: `iss == "https://securetoken.google.com/<project>"`.
- `firebase-aud`: `aud == <project>`.
- `firebase-sub`: `sub` is present.
- `firebase-roles`: `roles` is a non-empty list.

The script prints that the signature is not checked here, because the gateway's adapter verifies
it.

`README.md` (spec §5.3, §5.4, §5.6) covers:
- what the overlay changes (the six items) and what it never touches;
- one realm serves one system, and why;
- ask the Keycloak team for a realm-scoped admin account, not the master admin;
- `overlay.env` keys and the environment-only variables;
- running it (`docker run` path, `KCADM`, `KC_DOCKER_NETWORK`) and re-running it (change
  `overlay.env`, re-run, export again);
- the order of setup and the realm export as the record (no secrets in it);
- the output lines;
- `--test-client` and `--remove-test-client`, dev and staging only;
- conformance at both levels;
- the User Profile note (declare a custom claim's attribute first; Keycloak 26 drops undeclared
  attributes silently);
- session length, which is decided by the realm's SSO Session Idle/Max and Offline Session
  Idle/Max (the team's settings, untouched by the overlay), while the gateway still asks on every
  request;
- the local demo (`docker compose -f compose.yml up -d --wait`,
  `--profile overlay run --rm overlay`, `KEYCLOAK_IMAGE`);
- the four values per service, including the internal
  `jwk-set-uri http://keycloak:8080/realms/<realm>/protocol/openid-connect/certs`.

`GO-LIVE.md` is the spec §5.6 checklist, numbered, in that order, as `- [ ]` items:
1. What to ask the Keycloak team for.
2. Run the overlay.
3. Put the gateway secret in the gateway's secret store.
4. Set the four values on the services and the gateway, with the internal `jwk-set-uri`.
5. Run the configuration check (and the token level before prod).
6. `--remove-test-client` before prod.
7. Export the realm.
8. Ask for the public host behind the gateway as the auth host, and
   `hostname-backchannel-dynamic=true`.
9. Confirm the gateway routes only the auth-host allowlist, never `/admin`, the introspection
   endpoint or `/clients-registrations`.
10. No back-channel logout URL on the gateway client.

- [ ] **Step 1: Add the harness steps.**
  - `conformance-tokens`: `run_conformance … 0 -- --tokens`. Every token check name is `ok`, and
    `'^conformance: 19 passed, 0 failed$'`.
  - `refuse-prod-tokens`: `run_conformance … 2 ENVIRONMENT=prod KC_URL=http://127.0.0.1:9 -- --tokens`,
    `expect_line … 'refused when ENVIRONMENT=prod'`.
  - `firebase-good`: build a token with `jq -nc … | base64 | tr '+/' '-_' | tr -d '=\n'`, using
    the header `{"alg": "RS256"}`, the payload
    `{"iss": "https://securetoken.google.com/demo-project", "aud": "demo-project", "sub": "u1", "roles": ["doctor"]}`
    and the signature `x`. Run `run_conformance firebase-good any -- --firebase demo-project --token <t>`
    (`any` = do not assert the exit code: discovery needs the internet). Expect `ok   firebase-iss`,
    `ok   firebase-aud`, `ok   firebase-sub` and `ok   firebase-roles`.
  - `firebase-bad`: payload `{"iss": "https://securetoken.google.com/demo-project", "aud": "other"}`.
    Exit 1, with `FAIL firebase-aud`, `FAIL firebase-sub` and `FAIL firebase-roles`. Let
    `run_conformance` and `run_overlay` accept `any` as EXIT.
  - `remove-test-client`: `run_overlay … 0 -- --remove-test-client`, with
    `'^removed client demo-api-conformance$'` and `'^removed user conformance-user$'`. Then
    `expect_admin "/admin/realms/demo/clients?clientId=demo-api-conformance" 'length == 0'`, and
    `run_overlay run-3 0 --` (without `--test-client`) gives `'^overlay: 0 changes$'`.
  - Final line of the harness: `ok   keycloak overlay (all steps)`.
- [ ] **Step 2:** Run the build. Expected: FAIL at `conformance-tokens`.
- [ ] **Step 3:** Implement the token level and the Firebase mode. Write `README.md` and
  `GO-LIVE.md`.
- [ ] **Step 4:** Run `bash scripts/build-keycloak-overlay.sh`. Expected: every step `ok`, the last
  line `ok   keycloak overlay (all steps)`, exit 0, and no `elioo-keycloak` container left. Run
  `bash scripts/check-skill.sh platform names`. Expected: both `ok`.
- [ ] **Step 5:** Commit `feat(platform): conformance token level and Firebase mode; Keycloak README and GO-LIVE`.

### Task 9: The Firebase role tool and the Firebase README

**Files** (all under `skills/elioo-java-style/platform/firebase/`):
- Create: `roles-tool/settings.gradle` (`rootProject.name = 'roles-tool'`).
- Create: `roles-tool/gradle/libs.versions.toml`, with versions:
  - `firebase-admin = "9.12.0"`;
  - `junit = "6.1.3"`;
  - `mockito = "5.25.0"`;
  - `assertj = "3.27.7"`.
- Create: `roles-tool/build.gradle`:
  - plugins `application`;
  - toolchain `JavaLanguageVersion.of(25)`, `mavenCentral()`;
  - `implementation libs.firebase.admin`;
  - test: the JUnit BOM, `junit-jupiter`, `junit-platform-launcher` (runtimeOnly), mockito and
    assertj;
  - Mockito as a Java agent: `configurations { mockitoAgent }`,
    `mockitoAgent(libs.mockito) { transitive = false }`, and
    `test { useJUnitPlatform(); jvmArgs "-javaagent:${configurations.mockitoAgent.asPath}" }`;
  - `application.mainClass = 'com.elioo.platform.firebase.roles.RolesTool'`.
- Create: the wrapper (`roles-tool/gradlew`, `roles-tool/gradlew.bat`,
  `roles-tool/gradle/wrapper/gradle-wrapper.jar`, `roles-tool/gradle/wrapper/gradle-wrapper.properties`).
  Generate it with `gradle wrapper --gradle-version 9.9.2` from the distribution under
  `~/.gradle/wrapper/dists`, as `build-sample.sh` does. It is committed, as in `demo/`.
- Create: `roles-tool/src/main/java/com/elioo/platform/firebase/roles/RolesCommand.java` and
  `RolesTool.java`.
- Test: `roles-tool/src/test/java/com/elioo/platform/firebase/roles/RolesCommandTest.java` and
  `RolesToolTest.java`.
- Create: `README.md`.
- Modify: `scripts/check-skill.sh`:
  - `check_hygiene` scans `$S/platform` as well as `templates` and `kit` (`getMessage()` ban and
    import order);
  - `PLATFORM_FILES` gains `firebase/README.md`, `firebase/roles-tool/build.gradle`,
    `firebase/roles-tool/gradlew` and the two main classes.

**Interfaces (Produces):**

```java
public final class RolesCommand {
    public static final String ROLES_CLAIM = "roles";
    public RolesCommand(FirebaseAuth auth, PrintStream out, PrintStream err);
    public int run(String... args);   // 0 done; 1 Firebase error or unknown user; 2 usage
    // set <email> <role,role>   show <email>   revoke <email>
}
public final class RolesTool {
    public static void main(String[] args);   // System.exit(launch(System.getenv(), args, System.out, System.err))
    static int launch(Map<String, String> env, String[] args, PrintStream out, PrintStream err);
    // GOOGLE_APPLICATION_CREDENTIALS blank -> 2, "GOOGLE_APPLICATION_CREDENTIALS is not set: point it at the service-account key"
    // else FirebaseApp from GoogleCredentials.getApplicationDefault(), then new RolesCommand(FirebaseAuth.getInstance(app), out, err).run(args)
}
```

Rules:
- Roles are split on `,`, trimmed and lower-cased (`Locale.ROOT`). Empty items are dropped, and
  duplicates are removed in order. Each must match `[a-z][a-z0-9-]*`. An empty list or a bad name
  exits 2, naming it.
- `set` reads `getUserByEmail(email).getCustomClaims()`, puts `roles` as a `List<String>`, keeps
  every other claim, and calls `setCustomUserClaims(uid, merged)`. It prints
  `roles of <email> (uid <uid>): <r1,r2>` and
  `effective at the user's next token refresh (up to 1 hour) or when the app forces one`.
- `show` prints the same `roles of …` line, with `(none)` when the claim is missing.
- `revoke` calls `revokeRefreshTokens(uid)` and prints
  `revoked refresh tokens of <email> (uid <uid>); the gateway refuses their tokens from now on`.
- On a `FirebaseAuthException`:
  - `AuthErrorCode.USER_NOT_FOUND` prints `no user with email <email>` to err, exit 1;
  - any other prints `firebase error: <getErrorCode()>/<getAuthErrorCode()>`, exit 1, never the
    exception message (guide §7).
- Usage (no args, an unknown command, a missing argument) prints the three command lines to err,
  exit 2.

- [ ] **Step 1: Write the failing tests.** Use `@Nested` and `@DisplayName` per guide §11.
  `FirebaseAuth`, `UserRecord` and `FirebaseAuthException` are Mockito mocks (inline mock maker;
  the classes are final).
  - `Set.writesRolesAsLowerCaseList`: user `u1` with `{}` claims; `run("set", "a@example.com", " Doctor, admin,doctor")`
    returns 0. Verify `setCustomUserClaims("u1", Map.of("roles", List.of("doctor", "admin")))`.
    out contains `roles of a@example.com (uid u1): doctor,admin`.
  - `Set.keepsOtherClaims`: claims `{"tier": "gold", "roles": ["patient"]}`, then
    `set … doctor`. Verify `setCustomUserClaims("u1", Map.of("tier", "gold", "roles", List.of("doctor")))`.
    This is Review Focus 5.
  - `Set.refusesBadRoleName`: `"doc tor"` and `"ad$min"` each return 2, err names the role, and
    `setCustomUserClaims` is never called.
  - `Set.refusesEmptyList`: `""` and `" , "` return 2.
  - `Show.printsRoles` and `Show.printsNoneWithoutClaim`.
  - `Revoke.revokesRefreshTokens`: verify `revokeRefreshTokens("u1")`, return 0.
  - `Errors.unknownUserIsExitOne`: `getUserByEmail` throws a mock with `getAuthErrorCode()` =
    `USER_NOT_FOUND`. Return 1, and err is `no user with email a@example.com`.
  - `Errors.otherErrorNamesCodeNotMessage`: the exception's `getMessage()` returns `secret-detail`.
    err contains `firebase error:` and not `secret-detail`.
  - `Usage.noArgs`, `Usage.unknownCommand` and `Usage.missingEmail`: each returns 2.
  - `RolesToolTest.missingCredentialsIsExitTwo`:
    `launch(Map.of(), new String[] {"show", "a@example.com"}, out, err)` returns 2, and err names
    `GOOGLE_APPLICATION_CREDENTIALS`.
- [ ] **Step 2:** Run `(cd skills/elioo-java-style/platform/firebase/roles-tool && ./gradlew test)`.
  Expected: compilation failure, because `RolesCommand` doesn't exist yet.
- [ ] **Step 3:** Implement `RolesCommand` and `RolesTool`. Write `README.md` (spec §5.7):
  - The relaxations box at the top, as a blockquote: C6, C7, C8, C11 and C12, each with its cost
    (from spec §5.1), ending "If a system cannot accept these, it uses Keycloak".
  - One Firebase project per system and environment, and the sign-in providers.
  - Apps send `Authorization: Bearer <ID token>`, web included (no BFF).
  - The four values: `issuer-uri https://securetoken.google.com/<project>`, no `jwk-set-uri`,
    `JWT_AUDIENCE=<project>` and `elioo.security.roles-claim=roles`. The gateway uses provider
    `firebase` with the project id and the service-account key.
  - The service-account key lives in the secret store, used only by the gateway and the role tool.
  - The role tool's commands and when a change takes effect.
  - Conformance with `conformance.sh --firebase` (claims only; not part of the build).
- [ ] **Step 4:** Run `(cd skills/elioo-java-style/platform/firebase/roles-tool && ./gradlew build)`.
  Expected: `BUILD SUCCESSFUL`, with every test above passing. Run
  `bash scripts/check-skill.sh platform hygiene`. Expected: both `ok`.
- [ ] **Step 5:** Commit `feat(platform): Firebase profile — README with the relaxations, role tool (set, show, revoke)`.

### Task 10: Guide §6 subsection, rules, P48, SKILL.md trigger, README, final verification

**Files:**
- Modify: `skills/elioo-java-style/guide/06-inbound.md`. **Additions only, coordinated with the
  parallel kit plan, which owns the existing "Security" text:**
  - A NEW subsection `### Auth providers: Keycloak or Firebase`, inserted immediately before
    `### In a functional repo`. It contains:
    1. One paragraph:
       - one contract that the gateway and every service rely on;
       - the provider is chosen when a system starts (Keycloak for complicated systems, Firebase
         for simple ones and PoCs), and no service code branches on it;
       - a call made for a user forwards that user's token, with no client credentials;
       - "how the kit reads roles and what `aud` names are under Security above".
    2. The contract table C1–C13, verbatim from spec §5.1.
    3. The Firebase relaxations paragraph, verbatim from spec §5.1, with the rule in bold:
       **if a system cannot accept these, it uses Keycloak.**
    4. The per-system settings table, verbatim from spec §5.1, with the internal `jwk-set-uri` row.
    5. Setting up: Keycloak → `platform/keycloak/README.md` and `GO-LIVE.md` (overlay,
       conformance); Firebase → `platform/firebase/README.md` (role tool).
  - Append to the end of `### Rules`:
    - `- **Convention** The auth provider is chosen when a system starts: Keycloak, or Firebase only for a system that accepts its relaxations (C6, C7, C8, C11, C12); one that cannot uses Keycloak. (accepted: P48)`
    - `- **Convention** One Keycloak realm serves one system; it is set up with platform/keycloak/apply-overlay.sh and proven with conformance.sh before go-live, and the realm export is the record. (accepted: P48)`
    - `- **Convention** A call made for a user forwards that user's token; no client credentials or other machine identity between services, and work with no user behind it goes through event messaging. (accepted: P48)`
    - `- **Convention** No secret (client secret, admin password, service-account key) in git, in overlay.env or in a realm export. (accepted: P48)`
- Regenerate: `skills/elioo-java-style/RULES.md` with `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md`.
- Modify: `skills/elioo-java-style/decisions.md`. Add `## P48 Auth contract and providers` before
  `## Next id`, in the P41 entry format:
  - `Status: accepted`, `Decided: 2026-12-03`, `Proposed: 2026-12-03`.
  - `Evidence:` the spec path, plus "§6 says how a service verifies a token but not which auth
    server issues it, or what that server must issue".
  - `Today:` services verify JWTs from any issuer; nothing sets a realm up or checks one.
  - `Change:`
    - the contract C1–C13 in guide §6;
    - Keycloak for complicated systems, set up by the `platform/keycloak` overlay and checked by
      `conformance.sh`;
    - Firebase for simple systems and PoCs, with its relaxations written down, plus a role tool;
    - the kit's claim path and case rule (spec §5.2) and D4's audience wording are part of this
      decision and built by the kit plan.
  - `Cost:` a second source of realm setup (settled by order and the export); Firebase's
    relaxations.
  - `Lean: accept.`, `Guide section: 6`, and `Spec:` the spec path.
  - Set `## Next id: P49`. P47 is reserved for the flags server's plan.
- Modify: `skills/elioo-java-style/SKILL.md`. It must stay at 200 lines; no line is added.
  - Line 3 (`description:`): before " Not for other languages", insert
    ` Also for setting up auth: a Keycloak realm (overlay, conformance) or Firebase auth.`
  - Line 17 (the `kit/` bullet): append
    `; `platform/`: what a system runs beside its services: `platform/keycloak/` (set up auth on a Keycloak realm) and `platform/firebase/``.
- Modify: `README.md`.
  - The layout block gains:
    - `build-keycloak-overlay.sh   integration test: the Keycloak overlay and conformance against a local Keycloak` under `scripts/`;
    - `platform/   what a system runs beside its services: keycloak/ (overlay, conformance, compose, go-live), firebase/ (README, role tool)` under the skill.
  - The "one part:" list gains `platform`.
- Modify: `scripts/check-skill.sh`, in `check_platform`:
  - `guide/06-inbound.md` contains the line `### Auth providers: Keycloak or Firebase` and the
    fixed strings `C13`, `platform/keycloak/README.md`, `platform/firebase/README.md` and
    `if a system cannot accept these, it uses Keycloak`;
  - `SKILL.md` contains `platform/keycloak/`;
  - `decisions.md` has `## P48 ` with `Status: accepted`.

- [ ] **Step 1:** Add the `check_platform` assertions. Run `bash scripts/check-skill.sh platform`.
  Expected: `FAIL platform: …` for the guide heading, the SKILL.md phrase and P48.
- [ ] **Step 2:** Write the §6 subsection and rules, regenerate `RULES.md`, and write P48,
  `SKILL.md` and `README.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: every part `ok` (`names`,
  `decisions`, `guide`, `templates`, `kit`, `skill`, `hygiene`, `platform`), with `SKILL.md` at
  200 lines.
- [ ] **Step 4: Final verification.**
  - Run `bash scripts/build-keycloak-overlay.sh`. Expected: last line
    `ok   keycloak overlay (all steps)`, exit 0.
  - Run `(cd skills/elioo-java-style/platform/firebase/roles-tool && ./gradlew build)`.
    Expected: `BUILD SUCCESSFUL`.
  - Run `bash scripts/build-sample.sh` and `bash scripts/build-sample.sh --stack servlet`.
    Expected: `ok   sample full (Checkstyle checked … files)` on both stacks, as before (no kit
    file changed).
  - Run `git diff --name-only docs/platform-designs...HEAD`. Expected: no path under `kit/`,
    `templates/` or `tests/behaviour/`, and no deleted or changed existing line in
    `guide/06-inbound.md` (check with `git diff -U0 … guide/06-inbound.md | grep '^-[^-]'`, which
    must print nothing).
- [ ] **Step 5:** Commit `docs(skill): P48 auth contract and providers — guide §6 subsection, rules, trigger`.
  Then request a whole-branch review.

---

## Self-review notes

- **Spec coverage:**
  - §5.1 → Task 10.
  - §5.3 → Tasks 3–6.
  - §5.4 → Task 8 README.
  - §5.5 → Tasks 7–8.
  - §5.6 → Tasks 2, 6 and 8. The demos stay on the mock until the gateway is built, so nothing is
    done here.
  - §5.7 → Tasks 8 (`--firebase`) and 9.
  - §5.8 → Task 10 (P48, SKILL.md, RULES lines).
  - §6 security notes → Global Constraints, and Tasks 3, 6 and 8.
  - §7 failure modes:
    - missing realm, re-run, another system, merge and stricter value → Tasks 3–5;
    - prod token level → Task 8;
    - Keycloak unreachable → Task 3 for the overlay. The services' side belongs to the kit, and
      the gateway's side to the gateway.
  - §5.2 → excluded by design (the parallel plan).
- **Gateway amendments:**
  - no back-channel logout URL → Task 4 assertion and GO-LIVE item 10;
  - internal `jwk-set-uri` → the §6 settings table, the Keycloak README and GO-LIVE item 4;
  - the auth host behind the gateway → GO-LIVE items 8–9.
