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
  and no `tenancy/apply.sh`; it does not go with `--audit` or `--tenancy` itself.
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
  folder is named after. `common/` holds the fixtures with no stack type in them. `files/` is copied over the
  sample, `apply.sh` (optional) runs in it, and `EXPECT` holds what the failing build must print: line 1 the
  rule (for a rule that is a test, its name as the JUnit report prints it, the `@DisplayName` when it
  has one), the other lines what that failure must name. `build-sample.sh [--stack <stack>] --violation
  <rule>` succeeds only when the build fails with it. `TASKS` (optional) replaces the Gradle arguments
  (default `check -x integrationTest`), for a rule that fires only when the app starts, such as
  `route_role_not_configured`. Not every Enforced rule has one: the base ArchUnit layer rules (the domain
  free of framework types, the domain and application free of adapters, the package each suffix lives in,
  one response envelope, one error catalogue) and the Spotless, JaCoCo and base Checkstyle limits (package
  names, `System.out`, inline fully qualified names) rely on `ArchitectureTest` and the build gates that
  every sample build runs. Each folder and what line 1 of its `EXPECT` says (a rule name, or the message
  the failure prints):

  `violations/common/`:
  - `analytics_identifying_without_reason`: `an identifying column in clear needs a reason, or a hash`
  - `analytics_rename_needs_version`: `a column dropped, renamed or un-hashed at the same version asks for a version bump`
  - `application_is_free_of_web_types`: `application_is_free_of_web_types`
  - `audit_outbox_only_in_messaging_adapters`: `audit_outbox_only_in_messaging_adapters`
  - `checkstyleDomain`: `checkstyleDomain`
  - `domain_and_application_are_free_of_flags`: `domain_and_application_are_free_of_flags`
  - `domain_fields_are_final`: `domain_fields_are_final`
  - `domain_has_no_public_no_arg_constructor`: `domain_has_no_public_no_arg_constructor`
  - `domain_has_no_public_setters`: `domain_has_no_public_setters`
  - `domain_restore_only_from_persistence`: `domain_restore_only_from_persistence`
  - `dtos_are_records`: `dtos_are_records`
  - `idempotency_store_is_the_kits`: `idempotency_store_is_the_kits`
  - `kafka_listeners_return_void`: `kafka_listeners_return_void`
  - `kafka_producers_only_in_core_messaging`: `kafka_producers_only_in_core_messaging`
  - `kafka_types_only_in_core_and_inbound_messaging`: `kafka_types_only_in_core_and_inbound_messaging`
  - `mapstruct_unmapped_target`: `Unmapped target property: "note"`
  - `no_clock_free_now`: `no_clock_free_now`
  - `no_clock_free_now_new_date`: `no_clock_free_now`
  - `no_clock_free_now_system_clock`: `no_clock_free_now`
  - `owned_entities_use_owned_repositories`: `owned_entities_use_owned_repositories`
  - `public_route_is_a_tenant_route`: `Routes that are neither tenant nor platform routes`
  - `ref_entities_are_read_only`: `ref_entities_are_read_only`
  - `route_is_neither_tenant_nor_platform`: `Routes that are neither tenant nor platform routes`
  - `slices_share_dtos_not_domain`: `slices_share_dtos_not_domain`
  - `tenant_entities_name_no_schema`: `tenant_entities_name_no_schema`
  - `tenant_use_cases_are_transactional`: `tenant_use_cases_are_transactional`
  - `view_entities_are_copies`: `view_entities_are_copies`

  `violations/reactive/`:
  - `checkstyle_block_duration`: `Blocking call in a reactive service`
  - `checkstyle_block_first`: `Blocking call in a reactive service`
  - `checkstyle_block_in_job`: `Unbounded block()`
  - `checkstyle_block_outside_listener`: `Blocking call in a reactive service`
  - `checkstyle_to_future_get`: `Blocking call in a reactive service`
  - `db_pool_size_not_set`: `Pool setting missing`
  - `http_client_pool_not_set`: `Pool setting missing`
  - `no_unfiltered_repository_reads`: `no_unfiltered_repository_reads`
  - `route_role_not_configured`: `the startup route check read the live routes (a check that read none would pass for nothing)`

  `violations/servlet/`:
  - `application_is_free_of_web_types_servlet`: `application_is_free_of_web_types`
  - `db_pool_size_not_set`: `Pool setting missing`
  - `http_client_pool_not_set`: `Pool setting missing`
  - `no_functional_router`: `no functional router on the servlet stack`
  - `no_reactor_types_in_application`: `no_reactor_types_in_application`
  - `no_unfiltered_repository_reads`: `no_unfiltered_repository_reads`
  - `route_role_not_configured`: `the startup route check read the live routes (a check that read none would pass for nothing)`
- `up.sh`: with `--up` (a mode of `build-sample.sh`), the smoke test of the rendered sample: it builds
  the image, starts the compose stack and checks a create, its retry with the same `Idempotency-Key`
  (P44), a read, the trace and metrics reaching the development backend, and JSON logs on stdout.
