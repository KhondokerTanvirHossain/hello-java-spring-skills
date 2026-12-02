# Feature flags for elioo services: the client side (design)

Date: 2026-12-02. Status: draft for Tanvir's approval. Second project (the ff4j server) follows
this one with its own design.

## 1. Intent

Tanvir wants every API of every elioo service to be controllable at runtime by a feature flag,
with almost no code per API, on both stacks (reactive and servlet). The flags live in ff4j, which
runs as its own service (the second project). This project is the side every service gets from
the kit: how a service reads flags, and what a flag can do to an API.

What he wants flags for (his words, summarised):

1. Hide an unfinished API in production: deployed, but not callable until switched on.
2. Switch off a misbehaving API during an incident, without a deploy.
3. Switch an API between two implementations at runtime, globally. Example: cancelling an
   appointment with a refund, or without one; switch later without a deploy.

Later, maybe: give some users a new behaviour first. Not now: tiers ("premium doctors get the
refund variant") — Tanvir will work out tier management separately.

## 2. Goals, non-goals, anti-goals

Goals:
- Uses 1–3 on both stacks, with no flag code inside a slice for uses 1–2 and one bean
  declaration per switch for use 3.
- A flag outage (ff4j down, slow, empty, misconfigured) never takes an API down or slows a
  request: every flag read is in memory. The one exception (ruling R18): a strategy that fails
  to initialise turns its feature off, because a strategy only narrows who gets a feature and
  failing open would widen it.
- The same request answers the same status and code on both stacks (the skill's parity rule).

Non-goals (this round):
- The ff4j server (project 2).
- Tiers (a permanent "premium doctors get variant X" rule) and per-caller targeting of
  implementation switches: switches are ff4j properties, and ff4j rules apply to features, not
  properties, so switches stay global this round. Per-caller targeting of features (whitelists,
  percentages, dates, role permissions) is in scope through ff4j's own evaluator (§5.2).
- A/B experiments, metrics on variants.
- Changing an API's contract by flag. Versions stay in the path (`/api/v<n>/…`, §6); a flag
  never changes a request or response shape.

Anti-goals (a failure even if it works):
- A flag check that performs I/O on a request thread, or a blocking call on a reactive thread.
- Flag types (OpenFeature, ff4j) reaching `domain` or `application` code.
- Flags used as authorization: the security chain (deny-by-default, route roles) stays the only
  thing that decides who may call what.
- Permanent business rules living only in the flag server (the tier example): flags are for
  release and operational decisions.

## 3. Constraints (fixed decisions that apply)

Everything decided in the skill so far: hexagonal slices and the dependency direction (§4, §5),
the security chain and route-role rules (§6), logging rules (§7: ids only, never values; WARN
where a request is refused), the envelope and `ErrorCode` catalogue (§8), the pool rule (§9: the
kit's HTTP clients are the only sized pools), the stack split (`kit/common`, `kit/reactive`,
`kit/servlet`; rule tags), the harness and violation fixtures (every new Enforced rule has one),
D20, and the proposal protocol (this design becomes decision P41 when approved).

## 4. Approaches considered — chose A

| | Behind the kit's flag reader | Trade-off |
|---|---|---|
| **A (chosen)** | OpenFeature Java SDK, with a small ff4j provider written in the kit. The provider reads the central ff4j server's REST API in the background and keeps an in-memory snapshot. | Standard API; no ff4j types in services; services never touch the flag database; one provider to maintain. |
| B | ff4j library embedded in each service, reading the flag database through ff4j's JDBC store behind ff4j's cache | No provider to write, but every service needs the flag database's credentials and ff4j's blocking store calls sit inside services. |
| C | OpenFeature with flagd instead of ff4j | Best maintained, in-process by design, but not ff4j (Tanvir's choice of flag system). |

Why A: ff4j stays the system Tanvir operates; services stay free of its database and blocking
calls; ff4j's Spring Boot starter stops at 2.1 (Maven Central, checked 2026-12-02), so the clean
exit OpenFeature gives (swap the provider, not the services) matters.

Decided in the conversation:
- Default **on**: a route with no flag answers normally. Only an existing flag can switch an API
  off, so an empty or unreachable ff4j never takes an API down.
- An unfinished API is marked in code with `@Unreleased`; it stays off until its flag exists and
  is on.
- Two answers for an API that is off:
  - **Unreleased** (`@Unreleased`, flag not on): exactly what a route that does not exist
    answers — 404 with code `HTTP_404` (the §8 "no route" row), so the route's existence does
    not show. (Corrects the conversation's "`NOT_FOUND`": the no-route answer is `HTTP_404`.)
  - **Switched off** (released route, flag off): 503 with a new code `FEATURE_DISABLED`
    ("Temporarily unavailable"), so clients and gateways read "try later", not "gone".
  - Each refusal logs one WARN line with the flag name, the route pattern and the trace id
    (never request values).
- The route gate runs **after** the security chain, so an unreleased route behaves exactly like a
  missing one (401 without a token, then 404).

## 5. Design

### 5.1 Pieces (all in `core/`, nothing in slices but `@Unreleased` and switch beans)

| Piece | Where | What it does |
|---|---|---|
| Local ff4j snapshot | `kit/common` if it compiles against neither stack, else per stack | An in-memory ff4j instance (in-memory feature and property stores) holding the service's last fetched features (with strategies and permissions) and properties; replaced atomically on refresh |
| ff4j OpenFeature provider | `kit/<stack>/…/core/flags/` | Implements the OpenFeature provider API by asking the local ff4j instance, with the caller's id and roles as ff4j execution context; never does I/O in an evaluation |
| `FlagRefresher` | per stack | Fetches its service's features and properties from the ff4j server's REST API every `elioo.flags.refresh-interval` (default 10 s) and swaps the snapshot. Never on a request thread. HTTP client (my call, builder check): servlet uses the kit's `RestClient.Builder` (pool rule applies); reactive has no kit HTTP client yet (P36 is proposed), so the refresher gets its own `WebClient` on a named Reactor Netty `ConnectionProvider` sized on purpose — one connection, a pending limit of zero, connect and response timeouts from `elioo.flags.server.*` properties — in `core/flags`. This needs no decision on P36. |
| Route gate | per stack | After security and after handler mapping: resolves the matched route pattern, reads `route.<METHOD>.<pattern>` (e.g. `route.POST./api/v1/meds/patient/appointments`) with the caller's id and roles in the evaluation context, and refuses per §4 |
| `@Unreleased` | `kit/common` | Method-level annotation on a controller method (and, on reactive functional repos, the equivalent marker on a route); the gate treats such a route as off unless its flag is on |
| `FeatureSwitches` | per stack (or common) | `choose(String name, Class<T> port, Map<String, T> variants, String defaultVariant)` returns a proxy implementing `T`; each call routes to the variant named by the flag's string value; unknown or missing value → the default |
| `ErrorCode.FEATURE_DISABLED` | `kit/common` | `FEATURE_DISABLED(503, "Temporarily unavailable")` |

Example (use 3), declared once in the slice's config class:

```java
@Bean
CancellationPolicy cancellationPolicy(FeatureSwitches switches,
                                      RefundingCancellation refund, PlainCancellation plain) {
    return switches.choose("appointment.cancellation", CancellationPolicy.class,
                           Map.of("refund", refund, "plain", plain), "refund");
}
```

The service injects `CancellationPolicy` and never knows a flag exists. Both variants are plain
beans, each with its own tests.

### 5.2 Flag sources and failure behaviour

- Source: the ff4j server's REST API (`ff4j-webapi`, 3.0.0), base URL from
  `elioo.flags.server.base-url`. Boolean flags are ff4j features; string flags (switch
  variants) are ff4j properties. The builder confirms the exact endpoints and JSON against
  ff4j 3.0.0.
- ff4j rules take effect (Tanvir, 2026-12-02): a rule set in the ff4j console must behave in
  the service exactly as ff4j defines it. The refresher copies the service's features (with their
  flipping strategies and permissions) and properties into an **in-memory ff4j instance** inside
  the service (ff4j-core 3.0.0, in-memory feature and property stores); every evaluation asks that
  local instance, so the semantics are ff4j's own and no evaluation does I/O (safe on reactive).
  The caller's id and roles go into ff4j's execution context.
  - Built-in strategies (whitelist, blacklist, ponderation/percentage, release date, office hours,
    expressions over other flags) work as configured.
  - Permissions work, fed from the caller's roles through an ff4j authorizations manager backed by
    the security context. Safety line: a flag can only narrow, never widen — the security chain
    still decides who may call a route at all; a permission only decides whether the feature is on
    for that caller. A role without access to an API never gains it through a flag.
  - A custom strategy class the service does not have cannot run: the feature falls back to its
    plain `enable` value and the service logs one WARN naming the missing class.
  - A strategy that fails to initialise (or to evaluate) turns its feature off, with one WARN:
    the one exception to "misconfigured never takes an API down" (ruling R18), since failing
    open would widen who gets the feature.
- Namespacing on the shared server (my call, builder check): every flag of a service belongs to
  the ff4j group named after the service (`spring.application.name`), and switch names carry the
  service as prefix (`<service>.appointment.cancellation`); route flags are already unique
  because their pattern holds the service segment. The refresher fetches only its service's
  group (or fetches all and filters by group if ff4j 3.0.0's API has no group filter). This is
  the contract project 2 serves.
- Empty or smaller fetch (my call, builder check): a successful fetch always replaces the
  snapshot, even when empty, so deleting a flag takes effect. Default-on keeps every released
  route answering; only `@Unreleased` routes go back to 404, which is their correct state without
  a flag. Protecting the flag store from being wiped is project 2's job (backups, audit).
- Authentication to the server: the client sends a bearer token from configuration when one is
  set (`elioo.flags.server.token`), nothing otherwise. The server project decides the scheme; the
  client must not need code changes for it.
- `elioo.flags.enabled=false` (local runs, tests without a server): no refresher; the snapshot is
  empty, so every route is on except `@Unreleased` ones, and every switch uses its default. An
  `elioo.flags.local.*` property map may set flags for local runs.
- Startup does not wait for the first fetch. Until it arrives, code defaults apply.
- A failed refresh keeps the last snapshot. Logging: one WARN when refreshing starts failing (with
  the error code, never a URL with values), one INFO when it recovers; no line per failed attempt.
- A changed flag value logs one INFO line: name, old → new.
- Flag checks are in-memory lookups; no I/O and no contended lock on the request path. (The
  OpenFeature SDK takes a read lock per evaluation; its writers run only at startup and shutdown,
  so no request ever waits on it: ruling R15.)

### 5.3 Enforcement

- **Enforced (ArchUnit), both stacks:** `domain` and `application` do not depend on
  `dev.openfeature..`, `org.ff4j..` or `…core.flags..`. Violation fixture under
  `tests/sample/violations/common/`.
- The route gate, `@Unreleased`, the two refusals and `FeatureSwitches` are **Enforced (kit)**:
  kit integration tests prove them on each stack (refusal codes and statuses, after-security
  order, default-on, `@Unreleased` off until flagged, switch variants and default, refresh
  failure keeps the last snapshot, no I/O on the request path, and local ff4j rules: a
  whitelist or percentage strategy, a role permission that narrows but never widens access, and a
  missing custom strategy class falling back to `enable` with one WARN).
- Tests use OpenFeature's in-memory provider (or a test snapshot) to set flags per test; the
  ff4j REST API is mimicked with WireMock in the refresher's tests.

### 5.4 Guide and skill

- New guide section `## 15. Feature flags` (`guide/15-feature-flags.md`): the three uses, when to
  use a flag and when not (release and operational decisions only; never authorization; never a
  contract change; never a permanent business rule), naming, the two refusals, defaults, the
  switch pattern, testing, removing a flag after release. Rules tagged as usual.
- `check-skill.sh`: the fixed heading list grows to `§0–§15`; required phrases for §15.
- `SKILL.md`: one line in the four-jobs table / order of work pointing to §15 (within 200 lines).
- `templates/`: no new slice template; the switch example lives in §15. The sample fixtures gain
  one switch with two variants and one `@Unreleased` endpoint so the harness proves them.

### 5.5 Proof

- `scripts/build-sample.sh` (both stacks, full and `--kit-only`) green with the new kit tests and
  the sample's switch and `@Unreleased` endpoint; the new violation fixture fails as expected on
  both stacks; every existing fixture still passes; reactive and servlet counts reported.
- One behaviour tuning scenario: "Let a cancellation be done with or without a refund, switchable
  at runtime" on a kit-service; pass when the agent uses `FeatureSwitches`, keeps flag types out
  of the slice, tests both variants, and runs the build.
- Records: P41 accepted on the approval date with a link to this document; `## Next id` advances.

## 6. Left to the builder

Settled as my calls after the builder check: ff4j rules take effect through a local ff4j instance (Tanvir, §5.2), namespacing by
service group and prefix (§5.2), empty fetch replaces the snapshot (§5.2), the reactive
refresher's own sized `WebClient` (§5.1), and the demos (`demo/`, `demo-servlet/`) do not adopt
flags in this round (the sample fixtures and one behaviour scenario prove them).

- Where each piece lives (`common` vs per stack), by the existing rule: `common` holds only what
  compiles against neither stack.
- How the reactive gate sees the matched pattern after mapping (annotated controllers and
  functional routes) and how the servlet gate does (a `HandlerInterceptor` is the obvious
  candidate), provided the integration tests prove the after-security order and identical
  answers on both stacks.
- The ff4j REST endpoints and JSON mapping (confirmed against ff4j 3.0.0), and whether the
  provider uses ff4j's client classes or plain HTTP through the kit client.
- The refresher's scheduling mechanism per stack (no request thread; on reactive no blocking call
  on an event-loop thread).
- Exact log wording.

## 7. Risks

- ff4j 3.0.0's REST API shape may differ from older docs; the builder pins it with WireMock
  fixtures taken from the real 3.0.0 module.
- A route pattern change renames its flag; the guide says so, and the flag removal checklist in
  §15 covers it.
- Flag debt: flags left after release. §15 asks every flag to be removed once its decision is
  permanent; a later proposal may add an expiry check.
