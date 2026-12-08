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
- `fixtures/<stack>/`: what the templates expect to exist and do not provide: the owner slice
  (`patient`), the remote client behind `{{Remote}}ClientAdapter`, and (functional mode only)
  `RouteNames`. Also the feature-flag proof (GUIDE §15): a `ReadingRounding` domain policy
  with two variants behind `FeatureSwitches`, an `@Unreleased` endpoint that uses it, and their unit and
  integration tests. Paths are relative to the sample root; `controller-only/` is left out in
  functional mode and `functional-only/` in every other mode, so a service has one inbound style.
- `violations/<stack>/<rule>/`, else `violations/common/<rule>/`: one deliberate violation per
  Enforced rule; `common/` holds the fixtures with no stack type in them. `files/` is copied over the
  sample, `apply.sh` (optional) runs in it, and `EXPECT` holds the text the failing build must
  print. `build-sample.sh [--stack <stack>] --violation <rule>` succeeds only when the build fails with it.
  `TASKS` (optional) replaces the Gradle arguments (default `check -x integrationTest`), for a rule
  that fires only when the app starts, such as `route_role_not_configured`.
