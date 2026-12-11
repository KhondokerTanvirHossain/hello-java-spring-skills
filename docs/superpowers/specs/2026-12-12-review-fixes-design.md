# Skill review fixes — design

Date: 2026-12-12. Status: approved by the owner (triage table below, decisions F-18, F-19, F-21, F-30, F-71).

## Intent

A line-by-line review of `skills/elioo-java-style/` (1,060 files, plus the first pass) produced 72 findings
(`2026-12-12-skill-review-findings.md`, the full text with locations, quotes and suggested fixes). Each was then
checked against the code and judged: real or not, does it matter, is the suggested fix right under the skill's
settled decisions. This change fixes every accepted finding, on one branch, in one PR.

Non-goals: no new feature, no change to a settled decision beyond the amendments named here, no rework of code a
finding does not name. Anti-goal: an "adjust" finding fixed the reviewer's way instead of the way this table says.

## Owner decisions

- **F-18** `X-Subject-Ref`: logging `userId=ref:<value>` is allowed (P30: opaque ids, no hashing). Fix the wording
  "its value is never logged" (guide §6, `SubjectRef` Javadoc, any copy); add that a client must send an opaque id,
  never a name or an email (P30 convention).
- **F-19** `?type=` in list URLs: add to the P33 convention (guide §6, RULES) that a filter that picks a kind of
  record (an enum such as `type`) may be a query parameter; values about the person (readings, names, diagnoses,
  severity) may not. Samples and templates unchanged.
- **F-21** (and F-9): amend P12 with a dated note: the handler's base-package property was dropped; the handler
  covers every controller (§8). Remove `elioo.web.exception-handler.base-packages` from guide §3.
- **F-30**: tenant realm issuers fetch keys inside the cluster. New property `elioo.tenancy.internal-issuer-base`
  (ends with `/realms/`, like `issuer-base`; start-up refuses any other ending). The decoder factory picks the key
  source per issuer: the shared issuer uses Boot's `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` when set;
  a realm issuer uses `<internal-issuer-base><realm>/protocol/openid-connect/certs` when the property is set;
  otherwise `withIssuerLocation(issuer)` as today. `iss` is always checked against the public issuer, audiences as
  today. Both stacks; guide §18 and §6 updated.
- **F-71**: reword `tests/sample/README.md` to say which rules have a violation fixture; the ArchUnit layer rules
  and the Spotless, JaCoCo and base Checkstyle limits rely on `ArchitectureTest` and the build gates. No new fixtures.

## Design calls (Claude's, from the triage)

- **F-41**: `TenantRecordInterceptor` passes a record whose topic starts with `platform.` unchanged and binds no
  tenant: platform topics carry records about tenants, not data inside a tenant. Only `TenantRemovedListener`
  consumes a platform topic through a listener container today. Proven by an integration test that sends a removed
  tenant's record through a real Kafka container, on both stacks; the analytics smoke (`tests/analytics/up.sh
  --tenancy`) offboards a tenant and checks its rows are gone (F-61).
- **F-42**: keep the contract's login names `app_<service>` and `migrator_<service>` (the registry already creates
  them quoted, `DatabaseProvisioner`). Quote them in every kit SQL file and allow `-` in the test helper; do not
  switch to `{{schema}}`.
- **F-45**: republish writes removed tenants too (they are never tombstoned); README aligned.
- **F-67**: the void-listener fixture returns `CompletableFuture<Void>`, so it breaks only `kafka_listeners_return_void`.
- **F-51, F-36 rejected**; **F-9, F-50, F-58, F-61 duplicates** fixed by F-21, F-40, F-40 and F-41.

## Triage table

| # | Verdict | Sev | What | Fix / reason |
|---|---|---|---|---|
| F-1 | accept | Minor | SKILL.md inventory omits `platform/tenant-registry/` | add it |
| F-2 | adjust | Nit | "off the kit's RestClient.Builder" is ambiguous | reword only |
| F-3 | accept | Nit | stale guide range "00 to 15, 16, 17…" | "00 to 19" |
| F-4 | adjust | Minor | SKILL.md/§12 omit the `*Job` `.block(Duration)` exception | add it; docs only |
| F-5 | accept | Minor | §10 table-rule exceptions omit `idempotency_key` | add to RULES and §10 |
| F-6 | adjust | Minor | "shared never depends on services" is marked Enforced; only a cycle is refused | downgrade the badge; no new check |
| F-7 | adjust | Nit | "Testcontainers at 1.x" comment; Boot BOM is 2.0.5 | reword comments, keep the pin |
| F-8 | accept | Minor | §3 example injects `RequestLogProperties` without enabling it | enable it too |
| F-9 | dup | — | `base-packages` property | fixed by F-21 |
| F-10 | accept | Minor | §4 still lists file appenders (pre-P43) | fix the text |
| F-11 | adjust | Minor | stack-neutral §4 hardcodes `kit/reactive` and reactive names | `kit/<stack>/`, check servlet names |
| F-12 | accept | Important | guide example passes `null` id (D10: `Ids.newId()`) | fix the example |
| F-13 | accept | Important | naming table says `static from(domain)` (D9: MapStruct) | fix the table |
| F-14 | accept | Minor | "no version suffix" ignores `*ChangedV1` events | add the exception |
| F-15 | adjust | Minor | "the identity header" (D4: `Caller`) and reactive names | with F-11 |
| F-16 | adjust | Minor | reactive `listOwn` sample lacks `doOnSuccess`/`doOnError` | add them |
| F-17 | accept | Nit | dangling "(§5.7)" | point to `platform/firebase/README.md` |
| F-18 | adjust | Minor | "never logged" vs `userId=ref:<value>` | decided: allow it, fix the wording |
| F-19 | adjust | Minor | `?type=` enum filter in URLs vs P33 "ids only" | decided: P33 says a kind-of-record filter may be a query param; samples unchanged |
| F-20 | adjust | Minor | example log line prints `type=` beside `patientId` (P32) | fix the example |
| F-21 | adjust | Minor | §3 `base-packages` vs §8 | decided: amend P12, fix §3 |
| F-22 | accept | Important | `VitalSignEntity implements BaseEntity`, needs `OwnedEntity`: won't compile | fix the sample |
| F-23 | adjust | Minor | reactive `create` sample bypasses MapStruct | fix the mapper part only |
| F-24 | accept | Nit | "its own section comes with the messaging kit" (§16 exists) | update |
| F-25 | accept | Important | §11 INSERT samples fail before the check they prove | full NOT NULL columns, real uuid |
| F-26 | accept | Minor | controller test sample lacks idempotency config/header/arg | update the sample |
| F-27 | accept | Minor | `rest.http` POST lacks `Idempotency-Key` | add it |
| F-28 | accept | Minor | §14 wrong path, P-list stops at P18 | fix |
| F-29 | accept | Minor | `@Unreleased` sample puts a reading value in the query string | move to body; rename the flag line too |
| F-30 | adjust | Important | tenant realm keys fetched from the public issuer, ignoring internal JWK | decided: internal JWK base, both stacks |
| F-31 | accept | Minor | §12 compose omits `wal_level=logical` | add |
| F-32 | accept | Nit | templates README cites §10 for tenancy | §18 |
| F-33 | adjust | Minor | `getOwn` lacks success logging | add at DEBUG (§7: reads are DEBUG) |
| F-34 | adjust | Nit | reactive reads map `AppException` to `DATABASE_ERROR` | pass `AppException` through like `create`; latent only |
| F-35 | accept | Minor | handler lacks `doOnSuccess`, logs WARN in `validate` | match §7 |
| F-36 | **reject** | — | no reactive `ClientAdapterTest` template | deliberate: templates README and §11 say servlet-only or integration test |
| F-37 | accept | Minor | `ReportRefreshJob`, `RawLagGauge` lack `@NotMigrating` | add |
| F-38 | adjust | Minor | `DELETE` inside `concatMap` on a live Flux (against §16) | collect first; no hang today |
| F-39 | accept | Nit | `BaseDomain` Javadoc says id is null until stored | fix Javadoc |
| F-40 | accept | Important | tenant flag overrides dropped by `forService` and `localFlags` | fix both; tests through the refresher |
| F-41 | accept | **Critical** | analytics tenant removal dead-lettered by the tenant interceptor | interceptor lets `platform.*` through; real-Kafka test |
| F-42 | adjust | Important | unquoted `app_{{service}}` breaks on `health-record` | quote it (keep registry's names), not `{{schema}}` |
| F-43 | accept | Minor | 4 settings records print secrets in `toString()` | override `toString()` |
| F-44 | accept | Minor | registry Checkstyle names `com.elioo.audit` | `com.elioo.tenants` |
| F-45 | adjust | Minor | republish skips removed tenants | include removed; only matters if the topic is lost |
| F-46 | adjust | Minor | offboarding test can assert before the record is consumed | barrier record on the same key |
| F-47 | accept | Important | removed tenant's bad record quarantined after removal | check tenant first; lock in quarantine |
| F-48 | accept | Important | flags server still logs to files (pre-P43) | stdout JSON like the others |
| F-49 | accept | Nit | stale comments in flags-server build | reword |
| F-50 | dup | — | flags-server test skips `forService` | fixed with F-40 |
| F-51 | **reject** | — | Debezium signal group id | Debezium assigns the partition itself; group id doesn't split signals |
| F-52 | accept | Minor | `pull-allowlist.sh` without `set -e` | add; same python mode |
| F-53 | accept | Minor | wrong Debezium JMX name in GO-LIVE | `debezium.postgres:type=connector-metrics,context=snapshot,server=…` |
| F-54 | accept | Nit | GO-LIVE omits 1 of 5 alert metrics | add |
| F-55 | adjust | Minor | `check_hash` passes on two empty values; render-test hides stderr | guard empties; print stderr on FAIL |
| F-56 | accept | Nit | test named for a null key never tests one | add the case |
| F-57 | accept | Minor | reactive repository test lacks 4 suites the servlet one has | add them |
| F-58 | dup | — | `FeatureGateIntegrationTest` skips `forService` | fixed with F-40 |
| F-59 | accept | Minor | reactive criteria-builder test has 1 case | port the servlet cases |
| F-60 | adjust | Minor | flags smoke toggle passes on 000/302 | require 2xx/3xx to the right place; re-enable before Origin test |
| F-61 | dup | — | analytics smoke never offboards a tenant | fixed with F-41 |
| F-62 | accept | Minor | health wait matches "UP" anywhere | match top-level status |
| F-63 | adjust | Minor | audit, registry, connect build scripts don't check skipped tests | add the guard to those 3 |
| F-64 | accept | Minor | empty `docker stats` reads as 0 and passes | fail on empty |
| F-65 | accept | Minor | `kubectl` rejection falls back to YAML parse only | fail when kubectl ran and rejected |
| F-66 | accept | Nit | build-sample comment cites §10 for tenancy | §18 |
| F-67 | adjust | Minor | void-listener fixture also breaks the no-reactor rule | return `CompletableFuture<Void>` |
| F-68 | adjust | Minor | 2 analytics EXPECT files use method names | use the `@DisplayName`; leave the rename fixture |
| F-69 | adjust | Minor | fixture puts a reading value in a query string | POST with a body |
| F-70 | accept | Minor | fixture handler lacks `doOnSuccess` | add |
| F-71 | adjust | Minor | README says one fixture per Enforced rule; 11 ArchUnit rules have none | decided: reword README; no new fixtures |
| F-72 | accept | Nit | sample README omits tenancy, `service.env`, `up.sh` | add |

**Totals:** 40 accept, 26 adjust, 2 reject (F-36, F-51), 4 duplicates (F-9, F-50, F-58, F-61).
By my severity: 1 Critical, 9 Important, 43 Minor, 13 Nit.
