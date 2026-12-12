# Skill Review Fixes Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Fix every accepted finding of the 2026-12-12 skill review on one branch, so the guide, kit, templates,
platform components, scripts and sample fixtures agree with each other and with the settled decisions.

**Architecture:** One task per area, worst finding first: the three tenancy bugs (F-41, F-40, F-42), the issuer
keys (F-30), the platform components, then tests, scripts, fixtures, templates and the docs. Each code fix starts
with a test that fails on today's code (D20) and goes through the path production takes.

**Tech Stack:** Java 25, Spring Boot 4.1.3, Gradle 9.9.2, Spring Kafka, ff4j, Testcontainers (Postgres 17, Kafka
`apache/kafka:4.2.2`), bash.

**Spec:** `docs/superpowers/specs/2026-12-12-review-fixes-design.md` (decisions, design calls, the triage table).
Every finding's location, quote and suggested fix: `docs/superpowers/specs/2026-12-12-skill-review-findings.md`
(search for `### F-<n>:`). Where the table's "Fix / reason" differs from the findings file, **the table wins**.

## Global Constraints

- Branch `fix/skill-review`, worktree `../hjss-worktrees/review-fixes`. Never push. Every commit message ends with
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. One commit per task at least; the message names the
  F-numbers it fixes.
- Fix only the findings a task lists. Rejected F-36, F-51: no change. A finding marked "adjust" is fixed as the
  spec's table says, not as the findings file suggests.
- **Disk:** stop if free disk is under 5 GB (`df -h .` before each task). `docker system prune` only when the user
  says so.
- Never open, list or grep anything under `tests/behaviour/`. Never write an employer, company, client or product
  name. Example tenants: `alpha`, `beta`, `gamma`, `north-clinic`. Example hyphenated service: `health-record`.
- **Copies stay identical:** `platform/*/…/core/**` files are byte copies of `kit/` (checked by
  `bash scripts/check-skill.sh platform`). A kit file changed under `core/` is copied to every platform copy in the
  same commit. Guide snippets that `check-skill.sh guide` pairs with kit or template files change together.
- **Golden and committed files:** after running any script, `git status` must show only the files the task meant to
  change. A script that rewrites a committed file (for example `platform/analytics/tests/golden/`) is a bug to undo,
  not a change to commit.
- **Green after every task:** `bash scripts/check-skill.sh all`, plus the task's own verification. Both stacks carry
  the same test names. Fixed skill decisions hold: §4/§5 layering, §7 logging (D17, P32: no payloads, no exception
  messages, reads at DEBUG), §8 errors, D9 MapStruct, D10 `Ids.newId()` in the factory, D20 failing test first,
  P30 opaque ids and no hashing, P43 stdout JSON logs only.

## Review Focus

1. A `platform.tenant.v1` record for a tenant the directory already holds as `removed`, and one with no
   `tenant-id` header at all: the analytics listener runs and deletes the rows (Task 2, both cases tested).
2. A hyphenated service name (`health-record`) with tenancy **and** analytics: every role statement runs and the
   app login can connect (Task 4).
3. A tenant override `tenant.beta.<feature>` for a feature this service does not own is still dropped, while one
   for its own feature applies, through the refresher, in remote and local mode (Task 3).
4. `elioo.tenancy.internal-issuer-base` set without the `/realms/` ending: start-up refuses, as for `issuer-base`
   (Task 5).
5. An audit record of a removed tenant whose body is malformed, and one that fails while removal runs: dropped,
   never quarantined (Task 7).

---

### Task 1: Baseline

**Files:** none changed (the spec and plan are already committed).

- [ ] **Step 1:** `df -h .` (at least 5 GB free), `git status` clean, `git log --oneline -3` shows the spec commit.
- [ ] **Step 2:** Run the baseline and record the result and duration of each in the ledger:
  `bash scripts/check-skill.sh all`; `bash scripts/build-sample.sh`; `bash scripts/build-sample.sh --stack servlet`;
  `bash scripts/build-sample.sh --tenancy`; `bash scripts/build-sample.sh --stack servlet --tenancy`.
  Expected: all pass. A failure here is recorded and reported, not fixed in this task.

### Task 2: Platform topics pass the tenant interceptor (F-41, F-61) — Critical

**Files:**
- Modify: `skills/elioo-java-style/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantRecordInterceptor.java`
  (and its Javadoc; every platform copy if one exists)
- Test: the interceptor's unit test in `kit/common/tenancy/src/test/…` (create `TenantRecordInterceptorTest` if none)
- Test: `templates/{reactive,servlet}/analytics/tenancy/integrationTest/TenantRemovedIntegrationTest.java`
- Modify: `tests/analytics/up.sh` (the `--tenancy` part); `guide/18-tenancy.md` (where the interceptor is described)

**Interfaces:** Produces: `TenantRecordInterceptor.PLATFORM_TOPIC_PREFIX = "platform."` (public constant).

- [ ] **Step 1: Failing unit tests** in `TenantRecordInterceptorTest`:
  - `aPlatformTopicRecordPassesWithoutATenant`: record on `platform.tenant.v1` with no `tenant-id` header →
    `intercept` returns the same record, no exception, `TenantContext` holds no tenant.
  - `aPlatformTopicRecordOfARemovedTenantPasses`: header `tenant-id: beta`, directory holds `beta` as `REMOVED` →
    returns the record, no `RemovedTenantException`, no tenant bound.
  - `aServiceTopicRecordOfARemovedTenantIsStillRefused`: same header on `appointment.appointment.v1` →
    `RemovedTenantException` (today's behaviour, kept).
- [ ] **Step 2: Failing integration test**, both stacks, in `TenantRemovedIntegrationTest`: replace the direct
  `listener.on(...)` call with a record **sent to the real Kafka container** on `platform.tenant.v1` (key, value and
  `tenant-id` header exactly as the registry's `TenantEvents` writes a removed tenant), after the directory already
  holds the tenant as `REMOVED`. Assert with Awaitility that the tenant's rows in `raw.*`, `report.*_src` and
  `report.*` are gone and nothing reached `platform.tenant.v1.DLT` (or the service's DLT name). A second case sends
  the same record with no `tenant-id` header. Run `bash scripts/build-sample.sh --analytics --tenancy` and the
  servlet equivalent: the new tests FAIL (dead-lettered).
- [ ] **Step 3:** In `intercept`, return the record unbound when `record.topic().startsWith(PLATFORM_TOPIC_PREFIX)`;
  `afterRecord` unbinds nothing then. Javadoc: platform topics carry records about tenants, not data in one.
  Guide §18: one sentence where the interceptor is described.
- [ ] **Step 4:** Same builds pass on both stacks; `bash scripts/build-sample.sh --tenancy` both stacks pass.
- [ ] **Step 5 (F-61):** `tests/analytics/up.sh --tenancy`: after the isolation check, offboard one tenant the way
  production does (a removed record on `platform.tenant.v1`, as the registry writes it) and fail unless that
  tenant's rows are gone from `raw` and `report` within the script's usual wait, while the other tenant's rows stay.
  Run it with `bash scripts/build-sample.sh --demo-analytics --tenancy` if Docker is available (record the result);
  otherwise `bash -n tests/analytics/up.sh` and note it in the ledger.
- [ ] **Step 6:** `bash scripts/check-skill.sh all`; commit `fix(tenancy): platform topics pass the tenant interceptor — F-41, F-61`.

### Task 3: Tenant flag overrides survive the refresher (F-40, F-50, F-58)

**Files:**
- Modify: `kit/common/src/main/java/{{rootPath}}/core/flags/FlagDocument.java` (`forService`),
  `kit/common/src/main/java/{{rootPath}}/core/flags/FlagsProperties.java` (`localFlags`), platform copies
- Test: `FlagDocumentTest`, `FlagsPropertiesTest` (kit/common test sources);
  `kit/{reactive,servlet}/src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateIntegrationTest.java`;
  `platform/flags-server/src/integrationTest/java/com/elioo/flags/integration/TenantOverridesIntegrationTest.java`

**Interfaces:** Consumes `TenantFlagProperty` (its name format `tenant.<slug>.<feature>`). `forService(String
service, String groupJson, String propertiesJson)` keeps its signature.

- [ ] **Step 1: Failing tests:**
  - `forServiceKeepsTenantOverridesOfItsOwnFeatures`: group JSON has feature `meds.rounding`, properties JSON has
    `tenant.beta.meds.rounding=false` → `properties()` contains it.
  - `forServiceDropsTenantOverridesOfOtherFeatures`: `tenant.beta.billing.export=false` → absent.
  - `localTenantOverrideIsAProperty`: `elioo.flags.local.[tenant.beta.meds.rounding]=false` → in `properties`,
    not in `features`.
  - `FeatureGateIntegrationTest.routeFlagOffForOneTenantOnly` (both stacks): the override reaches the engine through
    the same path the refresher uses (`FlagDocument.forService(...)` on the JSON the flags server serves, then
    `replace`), not a hand-built `FlagDocument`. Fails today.
  - `TenantOverridesIntegrationTest.propertyFeedShowsTheOverride`: read the feed with `FlagDocument.forService(...)`
    for the route's service and assert the override is kept.
- [ ] **Step 2:** Run them: FAIL as described.
- [ ] **Step 3:** `forService` also keeps a property named `tenant.<slug>.<feature>` whose `<feature>` is one of the
  service's features (use `TenantFlagProperty` to parse it); `localFlags` puts every key starting with `tenant.` into
  `properties`.
- [ ] **Step 4:** `bash scripts/build-sample.sh` and `--stack servlet`; `bash scripts/build-flags-server.sh`: pass.
- [ ] **Step 5:** check-skill all; commit `fix(flags): tenant overrides survive the refresher — F-40, F-50, F-58`.

### Task 4: Quoted logins for hyphenated services (F-42)

**Files:**
- Modify: `kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql`,
  `kit/common/tenancy/src/main/resources/db/changelog/platform/create-outbox-event-table.sql`,
  `…/create-idempotency-key-table.sql`, `kit/common/analytics/src/main/resources/db/analytics/bootstrap-analytics.sql`,
  and every other kit SQL or properties file with an unquoted `app_{{service}}` / `migrator_{{service}}` identifier
  (`grep -rn 'app_{{service}}\|migrator_{{service}}' skills/elioo-java-style/kit skills/elioo-java-style/templates`)
- Modify: `kit/common/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/TenancySql.java` (service
  pattern `[a-z][a-z0-9-]{0,40}`, identifiers quoted); `kit/README.md` and guide §18 where the logins are described

- [ ] **Step 1: Failing test** `hyphenatedServiceProvisions` (kit/common/tenancy integration tests, the class that
  exercises `bootstrap.sql` with `TenancySql`): render `bootstrap.sql` with `{{service}} = health-record`, run it on
  the Testcontainers Postgres, provision tenant `alpha`, then connect as `app_health-record` and `SET ROLE` into
  `t_alpha__<context>_rw`. Fails today (syntax error / `IllegalArgumentException`). Add the analytics bootstrap to
  the same test when the analytics layer is present, or a twin test in the analytics integration tests.
- [ ] **Step 2:** Quote the identifier in SQL (`"app_{{service}}"`, `"migrator_{{service}}"`); string literals that
  compare `rolname` stay unquoted values (`'app_{{service}}'`). Do not change role names.
- [ ] **Step 3:** `bash scripts/build-sample.sh --tenancy` and `--tenancy-rls`, both stacks; `--analytics --tenancy`
  both stacks: pass.
- [ ] **Step 4:** check-skill all; commit `fix(tenancy): quote service logins so hyphenated names work — F-42`.

### Task 5: Tenant realm keys from inside the cluster (F-30)

**Files:**
- Modify: `kit/{reactive,servlet}/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionConfig.java`
  (`tenantIssuerDecoders`), `kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenancyProperties.java`
  (new `internalIssuerBase`), `TenantIssuers.java` (validation and normalising, like `issuerBase`),
  `kit/common/tenancy/src/main/resources/tenancy.properties` (commented example), guide §18 (realm paragraph) and
  §6 (the jwk-set-uri tables)
- Test: `TenantIssuerResolverTest` / `RealmIssuerIntegrationTest` on both stacks (same names)

**Interfaces:** Produces property `elioo.tenancy.internal-issuer-base` (`TenancyProperties.internalIssuerBase()`,
nullable `String`).

- [ ] **Step 1: Failing tests (both stacks):**
  - `realmKeysComeFromTheInternalBase`: `issuer-base=http://public.invalid/realms/` (unreachable),
    `internal-issuer-base` = a stub that serves the realm's JWKS at `<base>alpha/protocol/openid-connect/certs`;
    a token with `iss=http://public.invalid/realms/alpha`, signed by that key, the right audience → accepted.
  - `internalKeysStillCheckThePublicIssuer`: same setup, token `iss` = the internal URL → 401.
  - `sharedIssuerUsesJwkSetUri`: `issuer-base` set, Boot's `jwk-set-uri` points at the stub, `issuer-uri` is
    unreachable → a shared-issuer token is accepted.
  - `internalIssuerBaseMustEndWithRealms`: `internal-issuer-base=http://keycloak:8080/` → start-up fails with the
    same kind of message `issuer-base` gives.
  - Unset `internal-issuer-base` keeps today's tests green.
- [ ] **Step 2:** Implement the selection as the spec's F-30 decision states; validators unchanged.
- [ ] **Step 3:** `bash scripts/build-sample.sh --tenancy`, both stacks: pass.
- [ ] **Step 4:** check-skill all; commit `feat(tenancy): realm keys from an internal issuer base — F-30`.

### Task 6: Secrets out of `toString()` (F-43)

**Files:** `kit/common/analytics/src/main/java/{{rootPath}}/core/analytics/CdcSettings.java`;
`platform/gateway/services/gateway/src/main/java/com/elioo/gateway/{activity/ActivityProperties,auth/keycloak/KeycloakProperties,tenant/TenancyProperties}.java`.
Also check every other `@ConfigurationProperties` record in `kit/` and `platform/` with a password, secret, key or
`kafka` settings map; fix any found the same way and list them in the commit message.

- [ ] **Step 1: Failing tests** (one per record, `toStringHidesTheSecret`): build the record with a secret
  `s3cr3t-value` (and a `kafka` map holding `sasl.jaas.config=… password="s3cr3t-value"`) → `toString()` does not
  contain `s3cr3t-value`; it shows `***` when set and `none` when blank, like `MigrateProperties`.
- [ ] **Step 2:** Override `toString()` following `MigrateProperties` / `FlagsProperties.Server`; a `kafka` map
  prints its keys only.
- [ ] **Step 3:** `bash scripts/build-gateway.sh`; `bash scripts/build-sample.sh --analytics` both stacks: pass.
- [ ] **Step 4:** check-skill all; commit `fix: settings records hide secrets in toString — F-43`.

### Task 7: Audit drops a removed tenant's records, quarantine included (F-47)

**Files:** `platform/audit/src/main/java/com/elioo/audit/adapter/in/messaging/AuditEventListener.java`,
`…/adapter/in/messaging/RecordQuarantine.java`, `…/store/QuarantineStore.java`; audit integration tests.

- [ ] **Step 1: Failing integration tests** (through the real Kafka container, as the existing audit tests do):
  - `removedTenantsMalformedRecordIsDroppedNotQuarantined`: tenant `beta` removed (`remove_tenant_streams` done);
    a record with `tenant-id: beta` and an unparseable body → `audit.removed-tenant.dropped` +1, no row in
    `audit.audit_quarantine` for `beta`.
  - `quarantineRefusesARemovedTenant`: `QuarantineStore.quarantine(record, error, "beta")` after removal → no row.
- [ ] **Step 2:** In `onRecord`, read `TenantHeader.of(record)` and check `removedTenants` before parsing the body.
  `QuarantineStore.quarantine` runs in a transaction that takes `TenantLock.lockAndCheckRemoved(db, tenantId)` when
  `tenantId != null` and skips the insert for a removed tenant (count it as dropped).
- [ ] **Step 3:** `bash scripts/build-audit.sh`: pass. check-skill all; commit
  `fix(audit): a removed tenant's records are never quarantined — F-47`.

### Task 8: Tenant registry (F-44, F-45, F-46)

**Files:** `platform/tenant-registry/config/checkstyle/checkstyle.xml:8,73`;
`platform/tenant-registry/src/main/java/com/elioo/tenants/tenant/{TenantStore,TenantChange}.java`,
`platform/tenant-registry/README.md`;
`platform/tenant-registry/src/integrationTest/java/com/elioo/tenants/lifecycle/OffboardingFlowIntegrationTest.java`.

- [ ] **Step 1 (F-45), failing test** `republishIncludesRemovedTenants`: a removed tenant and a live one →
  `POST /api/tenants/republish` writes both to the outbox; the count returned includes both.
- [ ] **Step 2:** Add `TenantStore.listPublished()` (every tenant `listLive()` returns, plus `removed`, same lock
  and order) and use it in `republish()`; Javadoc and README say removed tenants are republished as proof.
- [ ] **Step 3 (F-46):** in `laterFailureNeverReplacesASuccess`, after sending the failed record on key
  `id + ":audit"`, send a barrier on the same key (a record the registry counts as invalid) and await
  `registry.results.invalid` +1 before asserting; run it and confirm it still passes.
- [ ] **Step 4 (F-44):** `com.elioo.audit` → `com\.elioo\.tenants` in the rule (line 73) and the comment (line 8).
- [ ] **Step 5:** `bash scripts/build-tenant-registry.sh`: pass. check-skill all; commit
  `fix(tenant-registry): republish removed tenants, test barrier, checkstyle root — F-44, F-45, F-46`.

### Task 9: Flags server logging and smoke (F-48, F-49, F-60, F-62 part)

**Files:** `platform/flags-server/src/main/resources/logback-spring.xml`, `platform/flags-server/Dockerfile`,
`platform/flags-server/build.gradle`, `platform/flags-server/gradle/integration-test-suite.gradle`, any test that
reads a log file (`AccountsIntegrationTest` per the finding); `tests/flags-server/up.sh`, `tests/flags-server/demo-up.sh`.

- [ ] **Step 1 (F-48):** Replace the logback config with the same stdout-JSON shape audit, gateway and the registry
  use (copy from `platform/audit/src/main/resources/logback-spring.xml`, change only the service-specific MDC field
  such as `consoleUser`); remove `LOG_DIR` from the Dockerfile and the two Gradle files; a test that read a log file
  reads captured output instead. (F-49) fix the two stale comments in `build.gradle`.
- [ ] **Step 2 (F-60):** `toggle` must answer 2xx, or 3xx whose `Location` is not the login page; `000` fails.
  Re-enable the flag before the same-origin (`Origin:`) toggle, then check it is off again.
- [ ] **Step 3 (F-62 here):** `wait_up`/health checks match the top-level `"status":"UP"` of `/actuator/health`
  (parse with `python3 -c 'import json,sys; …'` or a strict pattern on the first status), in both scripts.
- [ ] **Step 4:** `bash scripts/build-flags-server.sh`; `bash tests/flags-server/up.sh` if Docker is available.
- [ ] **Step 5:** check-skill all; commit `fix(flags-server): stdout JSON logs, stricter smoke checks — F-48, F-49, F-60, F-62`.

### Task 10: Analytics platform (F-52, F-53, F-54, F-55, F-56)

**Files:** `platform/analytics/pull-allowlist.sh`, `platform/analytics/GO-LIVE.md` (lines ~53-56, 144),
`platform/analytics/tests/pipeline.sh` (`check_hash`), `platform/analytics/tests/render-test.sh`,
`platform/analytics/smt/src/test/java/com/elioo/analytics/smt/HmacHashTest.java`.

- [ ] **Step 1 (F-56), failing test** `aNullKeyPassesThrough` in `HmacHashTest`: a record with a null key and a
  value → transformed value as usual, key null, no exception. Rename the existing test to `aTombstonePassesThrough`.
  If the new test fails, fix `HmacHash`.
- [ ] **Step 2:** F-52 `set -euo pipefail` and the same `python3 -I` for the check and the use; F-54 add
  `elioo_analytics_report_refresh_failures_total` to the GO-LIVE list; F-53 the MBean
  `debezium.postgres:type=connector-metrics,context=snapshot,server=<topic.prefix>,task=0`; F-55 `check_hash`
  fails when either value is empty, and `render-test.sh` keeps each render's stderr in its own file and prints it on FAIL.
- [ ] **Step 3:** `bash platform/analytics/tests/render-test.sh` passes and `git status` shows no golden file
  changed; `bash scripts/build-connect-image.sh` (runs the SMT tests) passes.
- [ ] **Step 4:** check-skill all; commit `fix(analytics): script guards, GO-LIVE metrics, null-key test — F-52..F-56`.

### Task 11: Kit test parity (F-57, F-59)

**Files:** `kit/reactive/src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java`,
`kit/reactive/src/test/java/{{rootPath}}/core/base/DynamicCriteriaBuilderTest.java`.

- [ ] **Step 1:** Port the servlet twin's `Save`, `FindLiveById`, `Update` and `Owned` nested suites to the reactive
  file, same nested class and method names, reactive types (`StepVerifier` or `block()` in tests as the file already
  does). Port the servlet `DynamicCriteriaBuilderTest` cases (mapped key, transient/unmapped key refused, value
  conversion, `FIELD_INVALID`) with the same names.
- [ ] **Step 2:** `bash scripts/build-sample.sh`: the new tests pass (they test existing behaviour). A new test that
  fails shows a real reactive bug: stop and report it in the ledger before changing main code.
- [ ] **Step 3:** check-skill all; commit `test(reactive): repository and criteria tests match servlet — F-57, F-59`.

### Task 12: Scripts (F-62 rest, F-63, F-64, F-65, F-66)

**Files:** `tests/messaging/demo-smoke.sh` (`wait_up`), `scripts/build-audit.sh`, `scripts/build-tenant-registry.sh`,
`scripts/build-connect-image.sh`, `scripts/measure-keycloak-realms.sh`, `scripts/build-gateway.sh`,
`scripts/build-sample.sh:625`.

- [ ] **Step 1:** F-62 same top-level status match as Task 9; F-63 add the `skipped == 0` guard (as
  `build-flags-server.sh` does) to audit, tenant-registry and connect; F-64 `container_mib` empty → the step fails
  with a reason; F-65 when `kubectl` exists and the dry-run rejects a manifest, fail (fall back to the YAML parse
  only when kubectl is missing or cannot reach an API server: tell the two apart from kubectl's output); F-66 §10 → §18.
- [ ] **Step 2:** `bash -n` on every changed script; `shellcheck` if installed. Prove each guard bites once by hand
  (feed the empty value or bad manifest in a scratch copy under the scratchpad, never in the repo) and note it in
  the ledger.
- [ ] **Step 3:** check-skill all; commit `fix(scripts): checks fail on empty or rejected input — F-62..F-66`.

### Task 13: Sample fixtures and README (F-67, F-68, F-69, F-70, F-71, F-72)

**Files:** `tests/sample/violations/common/kafka_listeners_return_void/…/VitalSignMonoListener.java`;
`tests/sample/violations/common/{analytics_identifying_without_reason,analytics_rename_needs_version}/EXPECT`;
`tests/sample/fixtures/{reactive,servlet}/controller-only/…/RoundedReadingController.java`,
`tests/sample/fixtures/reactive/functional-only/…/RoundedReadingHandler.java`, the router and the
`RoundedReadingApiIntegrationTest` that call them; `tests/sample/README.md`.

- [ ] **Step 1:** F-67 the listener returns `CompletableFuture<Void>` (no reactor import), class renamed only if
  `EXPECT` names it (update `EXPECT` to match). F-68 line 1 of each EXPECT is the rule test's `@DisplayName`
  exactly as the report prints it (read the test). F-69 the rounding endpoint takes the reading in a POST body
  (both stacks, the handler and its test), no value in the URL. F-70 add `.doOnSuccess` DEBUG logging like the
  controller. F-71 reword README line 33 as the spec says. F-72 add `--tenancy`/`--tenancy-rls`
  (`tenancy/apply.sh`, `TENANCY`), `--analytics-service` (`analytics/service.env`) and `--up` (`up.sh`).
- [ ] **Step 2:** `bash scripts/build-sample.sh --violation kafka_listeners_return_void` and `--stack servlet`;
  the two analytics violations (with the flags they need); `bash scripts/build-sample.sh --functional`; default
  both stacks: all pass.
- [ ] **Step 3:** check-skill all; commit `fix(sample): fixtures break only their rule, no values in URLs — F-67..F-72`.

### Task 14: Templates (F-33, F-34, F-35, F-37, F-38)

**Files:** `templates/{reactive,servlet}/main/application/service/{{Feature}}Service.java`,
`templates/reactive/main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java`,
`templates/reactive/functional/adapter/in/handler/{{Feature}}Handler.java`,
`templates/{reactive,servlet}/analytics/main/adapter/in/schedule/ReportRefreshJob.java`, the `RawLagGauge` files,
`templates/reactive/analytics/tenancy/main/adapter/out/persistence/repository/TenantDataR2dbcRepositoryImpl.java`;
the guide snippets `check-skill.sh guide` pairs with them.

- [ ] **Step 1:** F-33 `getOwn` logs success at DEBUG (reactive `doOnSuccess`); F-34 reactive reads pass
  `AppException` through like `create`; F-35 handler `doOnSuccess` in `listOwn`/`getOwn`, `validate` logs at the
  level §7 gives; F-37 `@NotMigrating` on `ReportRefreshJob` and `RawLagGauge`; F-38 collect the table names
  (`collectList()`) before issuing the `DELETE`s.
- [ ] **Step 2:** `bash scripts/build-sample.sh` and `--stack servlet`; `--functional`; `--analytics` and
  `--analytics --tenancy` both stacks: pass.
- [ ] **Step 3:** check-skill all; commit `fix(templates): logging, AppException pass-through, NotMigrating — F-33..F-38`.

### Task 15: SKILL.md, RULES.md, guide §1–§5, decisions (F-1–F-8, F-10–F-15, F-39)

**Files:** `SKILL.md`, `RULES.md`, `guide/01…05`, `guide/02-gradle.md` comments and the matching `kit/` Gradle
comments, `kit/common/src/main/java/{{rootPath}}/core/base/BaseDomain.java` Javadoc (and platform copies).

- [ ] **Step 1:** Each fix as the spec's table row says (F-4 lists `adapter/in/schedule/*Job` beside the listener;
  F-6 changes the badge only; F-7 keeps the pin, rewords; F-11/F-15 `kit/<stack>/` and stack-neutral names, checking
  the servlet names exist; F-15 "the identity header" → `Caller`).
- [ ] **Step 2:** `python3 scripts/rules-index.py` if RULES.md changed (as check-skill requires);
  `bash scripts/check-skill.sh all`; commit `docs: SKILL, RULES and guide §1–§5 match the kit — F-1..F-15, F-39`.

### Task 16: Guide §6–§19, templates README, decisions P12/P33 (F-16–F-29, F-31, F-32)

**Files:** `guide/06…19`, `templates/README.md`, `decisions.md` (P12 amendment, P33 clause),
`kit/common/src/main/java/{{rootPath}}/core/security/SubjectRef.java` Javadoc and its copies, `RULES.md` lines that
restate P33 or the subject ref.

- [ ] **Step 1:** Each fix as the table says, with the owner decisions F-18, F-19, F-21 worded as the spec gives
  them. F-25: the INSERT samples carry every NOT NULL column and a real uuid, so the check constraint is what
  fails. F-22, F-12, F-13, F-23 samples must compile against the kit as it is (compare with the templates).
- [ ] **Step 2:** check-skill all (guide pairing included); commit
  `docs: guide §6–§19 match the kit; P12 and P33 amended — F-16..F-32`.

### Task 17: Final verification

- [ ] **Step 1:** Full matrix, results in the ledger: check-skill all; build-sample default, `--functional`,
  `--kit-only`, `--messaging`, `--audit`, `--tenancy`, `--tenancy-rls`, `--analytics`, `--analytics --tenancy`, on
  both stacks where the mode exists; `scripts/build-{audit,flags-server,gateway,tenant-registry,connect-image}.sh`;
  the smoke tests that Docker allows (`tests/analytics/up.sh --tenancy`, `tests/flags-server/up.sh`).
- [ ] **Step 2:** A ledger table: every accepted or adjusted F-number → the commit that fixed it; rejected and
  duplicate ones with their reason. Any finding without a commit is a gap: fix it or report it.
- [ ] **Step 3:** `git status` clean apart from intended changes; no golden file changed; commit any ledger-free
  leftovers. Do not push.
