# Feature flags client implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Every elioo service on either stack has runtime feature flags read from an ff4j server:
- a route gate: default on, `@Unreleased` routes answer 404, switched-off routes answer 503
  `FEATURE_DISABLED`;
- implementation switches with no flag code in slices;
- ff4j's own rules, evaluated locally with no I/O on the request path.

**Architecture:**
- **Stack-neutral pieces (`kit/common/core/flags/`):** a local in-memory ff4j instance
  (`FlagEngine`), an OpenFeature provider over it, `FeatureSwitches`, the route decision rule,
  `@Unreleased` and the properties.
- **Per-stack pieces:**
  - a background refresher that fetches the service's flags from the ff4j server's REST API;
  - the route gate that runs after security and handler mapping;
  - the wiring.
- **Isolation:** slices never see flag types; an ArchUnit rule on both stacks enforces it.

**Tech Stack:** ff4j-core 3.0.0, OpenFeature Java SDK 1.23.0, Spring Boot 4.1.3 (Spring MVC and
WebFlux), Java 25, WireMock, Testcontainers. The harness is `scripts/build-sample.sh --stack`.

**Spec:** `docs/superpowers/specs/2026-12-02-feature-flags-client-design.md`, approved
2026-12-02. Read all of it first; section numbers below refer to it, and §N alone means
`skills/elioo-java-style/guide/NN-*.md`.

## Global Constraints

**Defaults and answers**
- Default on: a route with no flag answers normally. Only an existing flag can switch an API off.
- Unreleased (`@Unreleased`, flag not on): exactly the no-route answer, 404 `HTTP_404`, the same
  body and headers apart from the path and trace id.
- Switched off (released route, flag off): 503 `FEATURE_DISABLED`, with message "Temporarily
  unavailable".
- Each refusal logs one WARN line with the flag name, the route pattern and the trace id, and
  never request values.

**Request path**
- The gate runs after the security chain and after handler mapping.
- Every flag check is an in-memory lookup: no I/O, no lock, and no blocking on reactive threads.

**ff4j semantics**
- ff4j rules take effect, evaluated by a local ff4j instance.
- The caller's id and roles go into ff4j's execution context, and permissions come from the
  caller's roles.
- A flag can only narrow access, never widen it.
- A missing custom strategy class falls back to the feature's `enable` value, with one WARN
  naming the class.

**Naming and scope**
- Route flag name: `route.<METHOD>.<pattern>`, e.g. `route.POST./api/v1/meds/patient/appointments`.
- Switch flags are ff4j properties, prefixed by the service: `<spring.application.name>.<name>`.
- Each service's flags live in the ff4j group named after `spring.application.name`.
- Switches are global this round, with no per-caller targeting.

**Refresh**
- Refresh runs every `elioo.flags.refresh-interval` (default 10 s), never on a request thread.
- Startup does not wait for the first fetch; until it arrives the code defaults apply.
- A successful fetch replaces the snapshot, even when it is empty.
- A failed fetch keeps the last snapshot, logging one WARN when failures start and one INFO on
  recovery.
- A changed value logs one INFO line: name, old → new.

**HTTP clients**
- Servlet: the refresher uses the kit's `RestClient.Builder`.
- Reactive: the refresher has its own `WebClient` on a `ConnectionProvider` named
  `elioo-flags`, with 1 connection, a pending limit of 0, and connect and response timeouts from
  `elioo.flags.server.*`.

**Configuration** (servlet and reactive `application.properties`, each from an environment
variable with a stated default):
- `elioo.flags.enabled` (`FLAGS_ENABLED`, default `false`): a service runs without an ff4j server
  and stays safe;
- `elioo.flags.server.base-url`;
- `elioo.flags.server.token` (optional; sent as a bearer token when set);
- `elioo.flags.refresh-interval`;
- `elioo.flags.server.connect-timeout` and `elioo.flags.server.response-timeout`;
- `elioo.flags.local.*` (flags for local runs).

**Isolation:** `domain` and `application` never depend on `dev.openfeature..`, `org.ff4j..` or
`..core.flags..` (ArchUnit, both stacks).

**Other**
- Parity: the same request answers the same status and code on both stacks.
- All fixed skill decisions hold: §4/§5 layering, §6 security, §7 logging, §8 envelope, §9 pool
  rule, rule tags, D20.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Work on branch
  `feat/feature-flags-client`; no push.

## Review Focus

1. **No token on an `@Unreleased` route** answers 401, exactly as a missing route does, never
   404. This shows the gate runs after security (Task 5).
2. **The ff4j server answers 500, malformed JSON or nothing (timeout)** on consecutive refreshes:
   the last snapshot stays, with exactly one WARN for the outage and one INFO on recovery (Task 4).
3. **An operator typo in a switch value** (for example `refnd`) uses the default variant, with one
   WARN per bad value, not one per call (Task 3).
4. **An expression strategy that references another feature** evaluates against the local
   instance only: no I/O, with the result from the local snapshot (Task 2).
5. **A caller whose role has no access to a route** still gets 403 when a flag permission names
   that role, so a flag never widens access (Task 5).

---

### Task 1: Decision, catalog, common annotation and error code, and the ArchUnit ban

**Files:**
- Modify: `skills/elioo-java-style/decisions.md`. Add P41 "Feature flags for every API (client
  side)" with `Status: accepted`, `Decided: 2026-12-02` and a link to the spec, in the existing
  entry format. Set `## Next id: P42`.
- Modify: `skills/elioo-java-style/kit/common/gradle/libs.versions.toml` (versions `ff4j = "3.0.0"`
  and `openfeature = "1.23.0"`; libraries `ff4j-core = org.ff4j:ff4j-core` and
  `openfeature-sdk = dev.openfeature:sdk`, both stacks).
- Modify: both `kit/<stack>/gradle/service.build.gradle` (`implementation libs.ff4j.core`,
  `implementation libs.openfeature.sdk`); `guide/02-gradle.md` (keep the §2 blocks verbatim).
- Create: `kit/common/src/main/java/{{rootPath}}/core/flags/Unreleased.java` (`@Target(METHOD)
  @Retention(RUNTIME) public @interface Unreleased {}`).
- Modify: `kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java`. Add
  `FEATURE_DISABLED(503, "Temporarily unavailable")`.
- Modify: both `ArchitectureTest.java` files. Add the rule field
  `domain_and_application_are_free_of_flags`: no class in `..domain..` or `..application..`
  depends on `dev.openfeature..`, `org.ff4j..` or `{{root}}.core.flags..`.
- Create: `tests/sample/violations/common/domain_and_application_are_free_of_flags/`, with an
  application-layer class importing `{{root}}.core.flags.Unreleased`, plus `EXPECT` (the rule name,
  then the class name).

- [ ] **Step 1:** Write the fixture. Run
  `bash scripts/build-sample.sh --violation domain_and_application_are_free_of_flags`.
  Expected: `FAIL sample: … the rule did not fire`, because the rule doesn't exist yet.
- [ ] **Step 2:** Make the changes above. Check the Maven coordinates against Maven Central first.
- [ ] **Step 3:** Run the fixture on both stacks (`--stack reactive` and `--stack servlet`).
  Expected: `ok   sample --violation …` twice.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Run `bash scripts/build-sample.sh` and
  `bash scripts/build-sample.sh --stack servlet`. Expected: all ok, with counts unchanged from
  87/58 and 135/96.
- [ ] **Step 5:** Commit `feat(skill): P41 feature flags — catalog, @Unreleased, FEATURE_DISABLED, ArchUnit ban`.

### Task 2: `FlagEngine`, the local ff4j instance (common)

**Files:**
- Create in `kit/common/src/main/java/{{rootPath}}/core/flags/`: `FlagDocument.java` and
  `FlagEngine.java`.
- Test: `kit/common/src/test/java/{{rootPath}}/core/flags/FlagEngineTest.java`.

**Interfaces (Produces):**

```java
public record FlagDocument(Map<String, org.ff4j.core.Feature> features, Map<String, String> properties) {
    public static FlagDocument empty();
    public static FlagDocument parse(String featuresJson, String propertiesJson);   // ff4j-webapi 3.0.0 JSON
}
public final class FlagEngine {
    public FlagEngine(Clock clock);
    public void replace(FlagDocument document);                 // atomic swap of the whole local FF4j
    public Optional<Boolean> isOn(String feature, Caller caller); // empty = no such feature; caller may be null (anonymous)
    public Optional<String> property(String name);              // empty = no such property
}
```

- **Approach:**
  - Hold an `AtomicReference<FF4j>` built on ff4j's in-memory feature and property stores.
  - `isOn` reads the reference once per call, then builds a `FlippingExecutionContext` with
    `userId` and `roles`.
  - Permissions come from the caller's roles through an ff4j `AuthorizationsManager`. Its
    per-call value is held in a `ThreadLocal` that is set and cleared in `finally` inside `isOn`,
    because evaluation is synchronous.
  - A strategy class that can't be loaded makes the feature fall back to `enable`, with one WARN
    per missing class name, logged at `replace` time.

- [ ] **Step 1: Write the failing tests** (`@Nested` by behaviour, `@DisplayName` as in §11):
  - `missingFeatureIsEmpty`: `isOn("x", caller)` is empty, and `property("p")` is empty.
  - `enableDecides`: a feature with `enable=true` → `Optional.of(true)`; `false` → `Optional.of(false)`.
  - `whitelistStrategyUsesCallerId`: a whitelist of `u1` → on for `u1`, off for `u2`.
  - `ponderationIsDeterministicPerCaller`: the same caller gets the same answer on 100 calls.
  - `permissionNarrowsByRole`: `permissions=[DOCTOR]` → on for a caller with `DOCTOR`, off for
    `PATIENT` and for an anonymous caller.
  - `expressionReadsOnlyTheLocalSnapshot` (Review Focus 4): an expression feature `a & b`
    evaluates from local `a` and `b`. Prove that no store I/O happens by building the document
    from a fixture and evaluating with networking unavailable.
  - `missingCustomStrategyFallsBackToEnable`: a strategy class `com.example.Nope`, `enable=true`
    → on, with exactly one WARN naming `com.example.Nope` across two `replace` calls.
  - `replaceIsAtomic`: after `replace(doc2)`, every read sees `doc2`. A call that started before
    finishes against `doc1`; to test it, read inside a strategy that triggers `replace`.
  - `parseReadsFf4jWebapiJson`: parses JSON fixtures copied from ff4j-webapi 3.0.0's real output
    (`src/test/resources/flags/features.json`, `properties.json`).
- [ ] **Step 2:** Run the common tests through the harness (`bash scripts/build-sample.sh --kit-only`).
  Expected: compile failure, because the classes don't exist yet.
- [ ] **Step 3:** Implement `FlagDocument` and `FlagEngine`. Pin the ff4j-webapi JSON shape from
  the 3.0.0 artifact's sources or tests, and record which endpoints produce it in the class
  Javadoc.
- [ ] **Step 4:** Run `--kit-only` on both stacks. Expected: ok, with the new tests passing.
- [ ] **Step 5:** Commit `feat(kit): FlagEngine — local ff4j evaluation`.

### Task 3: OpenFeature provider, `FeatureSwitches` and the route decision (common)

**Files:**
- Create in `kit/common/src/main/java/{{rootPath}}/core/flags/`: `Ff4jFlagProvider.java`,
  `FeatureSwitches.java`, `RouteGateRule.java` and `FlagsProperties.java`.
- Tests: `Ff4jFlagProviderTest`, `FeatureSwitchesTest` and `RouteGateRuleTest`, under
  `kit/common/src/test/...`.

**Interfaces (Consumes):** Task 2's `FlagEngine`, plus `Caller` from common.

**Interfaces (Produces):**

```java
public final class Ff4jFlagProvider implements dev.openfeature.sdk.FeatureProvider {
    public Ff4jFlagProvider(FlagEngine engine);
    // boolean: engine.isOn(key, callerFrom(ctx)); empty -> default with ErrorCode.FLAG_NOT_FOUND
    // string:  engine.property(key);              empty -> default with ErrorCode.FLAG_NOT_FOUND
    // ctx: targetingKey = userId; attribute "roles" = list of role names
}
public final class FeatureSwitches {
    public FeatureSwitches(dev.openfeature.sdk.Client client, String service);
    public <T> T choose(String name, Class<T> port, Map<String, T> variants, String defaultVariant);
    // flag key = service + "." + name; resolved on every call of a port method (java.lang.reflect.Proxy)
}
public enum RouteDecision { ALLOW, UNRELEASED, DISABLED }
public final class RouteGateRule {
    public static String routeFlag(String method, String pattern);   // "route." + METHOD + "." + pattern
    public static RouteDecision decide(dev.openfeature.sdk.Client client, String flag, boolean unreleased, Caller caller);
    // no flag: unreleased ? UNRELEASED : ALLOW;  flag on: ALLOW;  flag off: unreleased ? UNRELEASED : DISABLED
}
@ConfigurationProperties("elioo.flags") @Validated
public record FlagsProperties(boolean enabled, Server server, @NotNull Duration refreshInterval, Map<String, String> local) {
    public record Server(String baseUrl, String token, @NotNull Duration connectTimeout, @NotNull Duration responseTimeout) {}
}
```

Rules:
- The OpenFeature provider is registered under a domain named after the service, never through
  the global default, so that parallel Spring test contexts don't share a provider.
- `FlagsProperties`: when `enabled` is true, a blank `baseUrl` refuses startup.

- [ ] **Step 1: Write the failing tests:**
  - **Provider:** found or not found for both types, with the caller context mapped to
    `FlagEngine.isOn(…, caller)`.
  - **`FeatureSwitchesTest`:**
    - `variantFromFlag`;
    - `missingFlagUsesDefault`;
    - `unknownValueUsesDefaultAndWarnsOnce` (Review Focus 3: 1,000 calls with `refnd`, one WARN);
    - `valueChangeTakesEffectOnNextCall`;
    - `defaultMustBeAVariant` (construction throws `IllegalArgumentException`);
    - `objectMethodsAreNotRouted` (`toString` and `equals` work).
  - **`RouteGateRuleTest`:** all six combinations of {no flag, on, off} × {released, unreleased},
    plus `routeFlag("post", "/api/v1/x/{id}")` returning `route.POST./api/v1/x/{id}`.
- [ ] **Step 2:** Run them. Expected: compile failure.
- [ ] **Step 3:** Implement the classes.
- [ ] **Step 4:** Run `--kit-only` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): OpenFeature provider over ff4j, FeatureSwitches, route decision`.

### Task 4: Refreshers and wiring, per stack

**Files:**
- Create in `kit/common/.../core/flags/`: `FlagSnapshotUpdater.java`. It is shared and owns the
  replace and the logging rules: `void succeeded(FlagDocument)` and `void failed(Throwable)`.
- Create `kit/servlet/.../core/flags/ServletFlagRefresher.java`. It uses the kit's
  `RestClient.Builder` and a single virtual-thread scheduled executor; with a token, it adds
  `Authorization: Bearer <token>`.
- Create `kit/reactive/.../core/flags/ReactiveFlagRefresher.java`. It has its own `WebClient` on
  the `elioo-flags` `ConnectionProvider` (see Global Constraints) and runs on `Flux.interval` with
  a non-event-loop scheduler.
- Create `kit/<stack>/.../core/flags/FeatureFlagsConfig.java` on both stacks. It provides the
  `FlagEngine`, the `Ff4jFlagProvider` registered under the service's domain, the OpenFeature
  `Client` and `FeatureSwitches`. It starts the refresher only when `elioo.flags.enabled=true`;
  otherwise it loads `elioo.flags.local.*` once.
- Modify both `application.properties` with the `elioo.flags.*` lines (Global Constraints), each
  with its reason. `application-local.properties`: `FLAGS_ENABLED` stays false.
- Tests: `kit/<stack>/src/test/.../core/flags/<Stack>FlagRefresherTest.java` on both stacks
  (WireMock).

**Interfaces (Consumes):** `FlagEngine`, `FlagDocument.parse`, `FlagsProperties`; on servlet, the
kit's `RestClient.Builder` bean.

- [ ] **Step 1: Write the failing tests** (both stacks, WireMock serving the Task 2 JSON
  fixtures under the group's endpoints):
  - `fetchReplacesSnapshot`;
  - `emptyFetchReplacesSnapshot`;
  - `failureKeepsLastSnapshotAndLogsOnce` (Review Focus 2: 500, then malformed JSON, then a
    timeout; one WARN; then one INFO when 200 is back);
  - `changedValueLogsOnce`;
  - `tokenSentAsBearer`;
  - `noTokenNoHeader`;
  - `refreshNeverOnRequestThread` (assert the thread name, or that the refresher's thread is not a
    Tomcat or Reactor event-loop thread);
  - `disabledLoadsLocalFlags`;
  - `enabledWithoutBaseUrlRefusesStartup`;
  - reactive only: `poolIsNamedAndSized` (`elioo-flags`, max 1, pending 0, checked through the
    pool metrics or the built provider).
- [ ] **Step 2:** Run. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` on both stacks. Expected: ok.
- [ ] **Step 5:** Commit `feat(kit): flag refreshers and wiring for both stacks`.

### Task 5: The route gate, per stack

**Files:**
- Servlet: create `kit/servlet/.../core/flags/FeatureGateInterceptor.java`, a `HandlerInterceptor`
  that reads `HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE` and `@Unreleased` on the
  `HandlerMethod`. Register it in `FeatureFlagsConfig` through a `WebMvcConfigurer`.
- Reactive: create `kit/reactive/.../core/flags/FeatureGate.java`. The mechanism is the builder's
  choice (spec §6), provided it:
  - runs after security and after mapping;
  - covers annotated controllers and functional routes;
  - honours an unreleased marker for functional routes: a route attribute
    `Unreleased.class.getName()` = `true`, documented in §15.
- Refusals:
  - **UNRELEASED:** produce exactly what the kit answers today for a route that doesn't exist (the
    same exception path, so the same 404 `HTTP_404` envelope and headers).
  - **DISABLED:** `AppException(ErrorCode.FEATURE_DISABLED, flag)`.
  - **Both:** one WARN with flag, pattern and trace id.
- Tests: `kit/<stack>/src/integrationTest/.../integration/flags/FeatureGateIntegrationTest.java` on
  both stacks, with test-only controllers.

- [ ] **Step 1: Write the failing integration tests** (both stacks, flags set through the
  in-memory provider or a test engine):
  - `noFlagAnswers`;
  - `flagOffIs503FeatureDisabled`;
  - `unreleasedWithoutFlagIs404LikeMissingRoute`: compare status, code, title and headers with a
    real missing route; `instance` and the trace id may differ;
  - `unreleasedWithFlagOnAnswers`;
  - `unreleasedWithoutTokenIs401` (Review Focus 1);
  - `flagPermissionNeverWidensAccess` (Review Focus 5): a route for role `doctor`, a flag whose
    permissions name `PATIENT`; a patient token still gets 403;
  - `whitelistTargetsCaller`: on for `u1`, 503 for `u2`;
  - `refusalLogsOneWarnWithoutValues`;
  - reactive only: `functionalRouteIsGated`.
- [ ] **Step 2:** Run. Expected: fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` on both stacks. Expected: ok, the same answers on both stacks,
  and counts reported.
- [ ] **Step 5:** Commit `feat(kit): route gate — default on, @Unreleased 404, switched off 503`.

### Task 6: Guide §15, skill text, checks and the sample proof

**Files:**
- Create: `skills/elioo-java-style/guide/15-feature-flags.md`, `## 15. Feature flags`. It covers:
  - the three uses (spec §1) and the when-not list (spec §2 anti-goals);
  - naming, defaults and the two refusals;
  - the local ff4j rules and the narrow-only permissions;
  - the switch pattern, with the spec's `CancellationPolicy` example and the service prefix added
    automatically;
  - the functional-route marker;
  - testing (in-memory provider), and removing a flag once its decision is permanent.

  It ends with `### Rules`, tagged per the rule (untagged when both stacks behave the same).
- Modify: `scripts/check-skill.sh`. `GUIDE_HEADINGS` gains `## 15. Feature flags`, the numbered
  loops go to 15, and §15's required phrases are `@Unreleased|FEATURE_DISABLED|FeatureSwitches|HTTP_404|route.|never authorization`.
- Modify: `skills/elioo-java-style/SKILL.md`, which must stay at 200 lines or fewer. The guide
  file list names `15-feature-flags.md`, and the four-jobs table's job 2 adds §15 when the slice
  has a switch or an unreleased endpoint.
- Regenerate: `RULES.md`.
- Modify: `kit/README.md` (rows for `core/flags`) and `templates/README.md` (one line pointing to
  §15).
- Modify the sample fixtures on both stacks (`tests/sample/fixtures/<stack>/…`):
  - one port `ReadingRounding` with two variants (`HalfUp` and `Floor`) behind
    `FeatureSwitches.choose("reading.rounding", …, "half-up")`, used by the sample slice's
    fixture service;
  - one `@Unreleased` endpoint;
  - fixture tests proving both variants and the 404.
- Modify `README.md`: §15 and P41 in the layout and status.

- [ ] **Step 1:** Add §15's phrases and heading to `check-skill.sh`. Run `check-skill.sh guide`.
  Expected: FAIL (no §15).
- [ ] **Step 2:** Write §15, the skill text and the README rows. Regenerate `RULES.md`.
- [ ] **Step 3:** Add the sample fixtures.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Then run both stacks in full and
  `--kit-only`, `--functional`, `--up` on both stacks, and every violation fixture on both stacks.
  Expected: all `ok`, with the counts reported.
- [ ] **Step 5:** Commit `docs(skill): guide §15 feature flags; sample proves switch and @Unreleased`.

### Task 7: Behaviour scenario and final verification

The controller orchestrates this task: runs and graders are fresh agents, per P26.

- Add tuning scenario 12 to `tests/behaviour/scenarios.md`: "Let a cancellation be done with or
  without a refund, switchable at runtime" on a servlet kit-service (`make-kit-fixture.sh <run>
  servlet`). Pass criteria:
  - (a) both variants are beans behind one port, chosen with `FeatureSwitches.choose`;
  - (b) no `dev.openfeature`, `org.ff4j` or `core.flags` import in `domain` or `application`;
  - (c) both variants and the default are tested;
  - (d) the build ran green before success is claimed;
  - (e) the reply names the flag and its values.
- Run it 3 times with separate graders, tune the wording against it if it fails, and record the
  results in `tests/behaviour/results-<date>.md`.
- Final: check-skill all, both stacks in every mode, every fixture, `--up` on both, and both
  demos, which must stay green unchanged. Then a whole-branch review.
