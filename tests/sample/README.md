# sample

Inputs for `scripts/build-sample.sh`, which renders the kit and templates (`common/` plus the
stack's folder; `--stack`, default `reactive`) into a real service under `build/sample/` and
builds it.

- `values.env`: the placeholder values.
- `error-codes.txt`: the codes `templates/README.md` says to add to `ErrorCode`.
- `--messaging` (a modifier of `build-sample.sh`, with the default mode, `--kit-only` or `--violation`): the
  service also publishes and consumes. It lays down `kit/{common,<stack>}/messaging/` and
  `templates/{common,<stack>}/messaging/`, makes the three appends of GUIDE §16 and runs `messaging/apply.sh`.
  A violation fixture holding a file named `MESSAGING` turns it on by itself.
- `messaging/apply.sh`: with `--messaging`, the edits that turn the rendered plain slice into a
  published one (templates/README.md "Messaging"), run in `build/sample/` after the placeholders are
  filled; a missing anchor fails the run and names it.
- `--audit` (a modifier of `build-sample.sh`, with the default mode only; implies `--messaging`): the
  slice also records an audit trail (GUIDE §17). It lays down `templates/{common,<stack>}/audit/` and runs
  `audit/apply.sh` after messaging's. Every other render holds no audit template.
- `audit/apply.sh`, `audit/<stack>-service-test.snippet`: with `--audit`, the edits that turn the
  published slice into an audited one (templates/README.md "Audit"): the service wiring, the four audit
  service tests (the snippet), `elioo.audit.enabled=true` in the service's `messaging.properties`, and the
  integration base running with messaging on; a missing anchor fails the run and names it.
- `--analytics` (a modifier of `build-sample.sh`, with the default mode or `--violation`): the service
  publishes to analytics (P52). It lays down `kit/common/analytics/` and `analytics/allowlist.yaml` and
  `allowlist.lock` (the slice's table, `{{owner_table}}_id` hashed). A violation fixture holding a file
  named `ANALYTICS` turns it on. Every other render holds no analytics file.
- `analytics/service.env`: with `--analytics-service` (a mode of `build-sample.sh`), the values laid over
  `values.env` to render the analytics service kind (P52) instead of the slice. A key here wins over the
  same key there.
- `--tenancy` (a modifier of `build-sample.sh`, with the default mode, `--kit-only` or `--violation`, and
  beside `--audit` or `--analytics`; with `--analytics-service` it is that service's identity-only tenancy
  (R18), with `--demo-analytics` the demo's tenancy overlay; implies `--messaging`): the service serves
  tenants (GUIDE §18, P51). It lays down
  `kit/{common,<stack>}/tenancy/` and `templates/{common,<stack>}/tenancy/`. A violation fixture holding a
  file named `TENANCY` turns it on by itself. `--tenancy-rls` (with the default mode or `--kit-only`) lays
  down the same layer for identity-only tenancy (`elioo.tenancy.isolation=rls`), with no tenancy template
  and no `tenancy/apply.sh`.
- `tenancy/apply.sh`: with `--tenancy`, the edits that turn the rendered slice into one that serves
  tenants, run after messaging's and audit's: the slice's tables move to the tenant changelog and name no
  schema, and its use cases run in tenant transactions; a missing anchor fails the run and names it.
- `fixtures/<stack>/`: what the templates expect to exist and do not provide: the owner slice
  (`patient`), the remote client behind `{{Remote}}ClientAdapter`, and (functional mode only)
  `RouteNames`. Also the feature-flag proof (GUIDE §15): a `ReadingRounding` domain policy
  with two variants behind `FeatureSwitches`, an `@Unreleased` endpoint that uses it, and their unit and
  integration tests. Paths are relative to the sample root; `controller-only/` is left out in
  functional mode and `functional-only/` in every other mode, so a service has one inbound style.
- `violations/<stack>/<rule>/`, else `violations/common/<rule>/`: a deliberate violation of the rule the
  folder is named after. Fixtures cover the domain and application rules, the messaging, audit,
  flags, tenancy and analytics rules, the clock rule, MapStruct's unmapped target, the stack's own
  Checkstyle rules and the checks that fire when the app starts (pool sizes, route roles). Not every
  Enforced rule has one: the base ArchUnit layer rules (the domain free of framework types, the domain
  and application free of adapters, the package each suffix lives in, one response envelope, one error
  catalogue) and the Spotless, JaCoCo and base Checkstyle limits (package names, `System.out`, inline
  fully qualified names) rely on `ArchitectureTest` and the build gates that every sample build runs.
  `common/` holds the fixtures with no stack type in them. `files/` is copied over the sample,
  `apply.sh` (optional) runs in it, and `EXPECT` holds what the failing build must print: line 1 the
  rule (for a rule that is a test, its name as the JUnit report prints it, the `@DisplayName` when it
  has one), the other lines what that failure must name. `build-sample.sh [--stack <stack>] --violation
  <rule>` succeeds only when the build fails with it. `TASKS` (optional) replaces the Gradle arguments
  (default `check -x integrationTest`), for a rule that fires only when the app starts, such as
  `route_role_not_configured`.
- `up.sh`: with `--up` (a mode of `build-sample.sh`), the smoke test of the rendered sample: it builds
  the image, starts the compose stack and checks a create, its retry with the same `Idempotency-Key`
  (P44), a read, the trace and metrics reaching the development backend, and JSON logs on stdout.
