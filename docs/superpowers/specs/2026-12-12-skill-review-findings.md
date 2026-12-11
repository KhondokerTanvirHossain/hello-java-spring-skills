# Elioo Java Style Review — Findings

Target versions: Java 25, Spring Boot 4.1.3, Gradle 9.9.2.

---

### F-1: `SKILL.md` omits `platform/tenant-registry/` from the `platform/` inventory
- Where: `skills/elioo-java-style/SKILL.md:18`
- Severity: Minor
- Category: agent-guidance
- Confidence: verified
- Quote: "`platform/`: what runs beside the services, or is copied whole: the flags server (`platform/flags-server/`, §15; ...), Kafka (`platform/kafka/`, §16), the audit service (`platform/audit/`, §17), analytics through CDC (`platform/analytics/`, §19: ...), the gateway (`platform/gateway/`: ...), auth on a Keycloak realm (`platform/keycloak/`) or Firebase (`platform/firebase/`)"
- Problem: `platform/tenant-registry/` exists alongside the other 7 platform components, but is not listed in `SKILL.md`'s file inventory.
- Impact: An agent asked to set up or inspect the tenant registry from `SKILL.md` alone does not know `platform/tenant-registry/` exists until it reads §18.
- Evidence: `ls -d skills/elioo-java-style/platform/*/` lists `platform/tenant-registry/`.
- Suggested fix: Add `the tenant registry (\`platform/tenant-registry/\`, §18)` to the `platform/` bullet in `SKILL.md:18`.

### F-2: Ambiguous phrasing "off the kit's `RestClient.Builder`" in `SKILL.md`
- Where: `skills/elioo-java-style/SKILL.md:199-200`
- Severity: Minor
- Category: agent-guidance
- Confidence: verified
- Quote: "never an outbound client off the kit's `RestClient.Builder` (`RestClientSsl`, `.requestFactory(…)`, `RestClient.create()`: §9)."
- Problem: "off the kit's `RestClient.Builder`" can be read as "derived from the kit's `RestClient.Builder`" (the opposite of the rule) rather than "outside of / bypassing the kit's `RestClient.Builder`".
- Impact: An agent scanning the `Never` checklist before reading §9 could misread the prohibition as banning the kit's `RestClient.Builder`.
- Evidence: `SKILL.md:199-200`; parenthetical lists bypassing mechanisms (`RestClientSsl`, `.requestFactory(…)`, `RestClient.create()`).
- Suggested fix: Reword to "never an outbound client that bypasses the kit's `RestClient.Builder` (no `RestClientSsl`, `.requestFactory(…)`, or `RestClient.create()`: §9)".

### F-3: Stale range wording in `SKILL.md` guide file list
- Where: `skills/elioo-java-style/SKILL.md:14`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote: "`guide/`: the guide, one file per section, `00-how-to-use.md` to `15-feature-flags.md`, `16-messaging.md`, `17-audit-and-activity.md`, `18-tenancy.md` and `19-analytics.md`"
- Problem: Sections 16–19 were appended individually after `to 15-feature-flags.md` instead of updating the range end.
- Impact: Minor readability clutter.
- Evidence: `SKILL.md:14`.
- Suggested fix: Change to "`00-how-to-use.md` to `19-analytics.md`".

### F-4: `.block(Duration)` exception in `adapter/in/schedule/*Job` (§19) omitted from `SKILL.md` and §12
- Where: `skills/elioo-java-style/SKILL.md:198`, `skills/elioo-java-style/RULES.md:235` (contradicts `skills/elioo-java-style/RULES.md:66`, `skills/elioo-java-style/RULES.md:285`)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`SKILL.md:198`: Never a blocking call outside tests (`.block()` and its kin, except `.block()` in an `adapter/in/messaging/*Listener`, §16)" / "`RULES.md:235`: Checkstyle: no blocking call in main code (`.block()`, `.block(Duration)`, `blockFirst`, `blockLast`, `blockOptional`, `toFuture().get()`), except `.block()` in an `adapter/in/messaging/*Listener` (§16)." vs "`RULES.md:66`: except `.block()` in an `adapter/in/messaging/*Listener` (§16) and `.block(Duration)` in an `adapter/in/schedule/*Job` (§19)"
- Problem: `SKILL.md` and §12's rule summary list only the §16 listener exception to the reactive blocking-call ban, omitting the §19 `.block(Duration)` exception in `adapter/in/schedule/*Job` that §5 and §16 state is allowed and suppressed in Checkstyle.
- Impact: An agent implementing or reviewing a reactive scheduled job (§19) and reading `SKILL.md` or §12 could reject valid `.block(Duration)` usage or think it violates the Checkstyle gate.
- Evidence: Direct quote from `SKILL.md:198`, `RULES.md:66`, `RULES.md:235`, `RULES.md:285` (to be cross-checked against `guide/12-build-and-ship.md` and Checkstyle config).
- Suggested fix: Add `and \`.block(Duration)\` in an \`adapter/in/schedule/*Job\` (§19)` to both `SKILL.md:198` and the source rule in `guide/12-build-and-ship.md` (then regenerate `RULES.md`).

### F-5: §10 table-rules exceptions list omits `idempotency_key` (§9)
- Where: `skills/elioo-java-style/RULES.md:207` (contradicts `skills/elioo-java-style/RULES.md:182`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`RULES.md:207`: Tables are snake_case singular with a named schema (a tenant table names none, §18), a `uuid` primary key (UUIDv7), named foreign keys, NOT NULL audit columns with no default, and `deleted_at` (exceptions: `outbox_event` and `*_view`, §16)." vs "`RULES.md:182`: The table [`idempotency_key`] is a stated exception to the table rules: no UUIDv7 id, no audit columns, no `deleted_at`."
- Problem: §10's table-structure rule lists `outbox_event` and `*_view` as the exceptions, omitting `idempotency_key` which §9 explicitly designates as a stated exception to the table rules.
- Impact: A reviewer or agent checking a Liquibase changeset against §10 alone may flag `idempotency_key` as violating §10.
- Evidence: Direct quote from `RULES.md:182` and `RULES.md:207` (to be cross-checked in `guide/10-liquibase.md`).
- Suggested fix: Update the exceptions parenthetical in `guide/10-liquibase.md` to `(exceptions: \`idempotency_key\`, §9; \`outbox_event\` and \`*_view\`, §16)` and regenerate `RULES.md`.

### F-6: §1 overstates Gradle cycle detection as enforcing "`shared/` never depends on `services/`"
- Where: `skills/elioo-java-style/guide/01-repository-shape.md:44-45`, `skills/elioo-java-style/guide/01-repository-shape.md:61`, `skills/elioo-java-style/RULES.md:12`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote: "**Enforced** `shared/` never depends on `services/` (Gradle refuses the project cycle)."
- Problem: Gradle only rejects a circular project dependency. If a `shared/<module>` depends on `services/<service>` and that service does not depend on that specific shared module, Gradle allows the build without error.
- Impact: Badge **Enforced** gives false confidence that the build prevents all `shared/ -> services/` dependencies when only cyclic ones are rejected.
- Evidence: Standard Gradle multi-project dependency resolution only forbids cycles, not directional `shared -> services` edges without an explicit check.
- Suggested fix: Either downgrade the badge to **Convention** (noting Gradle only catches cycles), or add a Gradle configuration check in the root `build.gradle` that fails if any `:shared:*` project declares a dependency on any `:services:*` project.

### F-7: Stale version comments in `guide/02-gradle.md` ("Testcontainers at 1.x", "Checkstyle 10.x")
- Where: `skills/elioo-java-style/guide/02-gradle.md:44`, `skills/elioo-java-style/guide/02-gradle.md:74`, `skills/elioo-java-style/guide/02-gradle.md:106`
- Severity: Nit
- Category: docs
- Confidence: likely
- Quote: "`// The Boot BOM manages Testcontainers at 1.x; the catalog's version must win.`" and "`// Checkstyle 10.x pulls in both guava and the legacy google-collections; prefer guava.`"
- Problem: Spring Boot 4.x's BOM already manages Testcontainers 2.x (not 1.x), and the version catalog on line 126 pins Checkstyle at `14.4.0` (not 10.x). The `ext['testcontainers.version']` override still works to pin the catalog's patch version (`2.0.5`), and the Guava capability resolution may still be harmless, but the comments describe older versions.
- Impact: Minor confusion for a reader checking whether the workarounds are still needed on Boot 4.1.3 / Checkstyle 14.4.0.
- Evidence: `guide/02-gradle.md:122-127` (`spring-boot = "4.1.3"`, `checkstyle = "14.4.0"`, `testcontainers = "2.0.5"`).
- Suggested fix: Update the comments to reflect Boot 4's Testcontainers 2.x BOM pin and Checkstyle 14.x (or verify if the Guava capability workaround is still needed in Checkstyle 14.4.0).

### F-8: `WebStarterAutoConfiguration` example injects `RequestLogProperties` while only enabling `WebStarterProperties`
- Where: `skills/elioo-java-style/guide/03-shared-modules.md:61`, `skills/elioo-java-style/guide/03-shared-modules.md:67`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote: "`@EnableConfigurationProperties(WebStarterProperties.class)` ... `public IWebFilter iWebFilter(Clock clock, RequestLogProperties properties)`"
- Problem: Line 12 states a shared module has one `@ConfigurationProperties` class (`WebStarterProperties`), and line 61 only enables `WebStarterProperties.class`. Line 67 then injects a separate `RequestLogProperties` bean that is neither enabled nor declared, so this auto-configuration would fail to wire `iWebFilter` unless `RequestLogProperties` is registered elsewhere.
- Impact: An agent copying the §3 starter example produces an auto-configuration that fails at startup with `NoSuchBeanDefinitionException` for `RequestLogProperties`.
- Evidence: `guide/03-shared-modules.md:12,61,67`.
- Suggested fix: Inject `WebStarterProperties properties` into `iWebFilter` (passing `properties.getRequestLog()` or `properties`), or register `RequestLogProperties` explicitly if it is intentionally separate.

### F-9: `elioo.web.exception-handler.base-packages` cannot be bound directly to `@RestControllerAdvice(basePackages = ...)`
- Where: `skills/elioo-java-style/guide/03-shared-modules.md:190`, `skills/elioo-java-style/guide/03-shared-modules.md:220`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote: "`elioo.web.exception-handler.base-packages=com.elioo.healthrecord`" / "`the handler's base package and problem URL are properties. (accepted: P12)`"
- Problem: Spring's `@RestControllerAdvice(basePackages = ...)` does not resolve `${...}` property placeholders in its annotation attribute (`ControllerAdviceBean` reads `basePackages` literally). Furthermore, `guide/08-errors.md` and `scripts/check-skill.sh:1053-1055` explicitly forbid `basePackages` on `GlobalExceptionHandler` because routing errors (no handler) never reach a package-restricted advice (see also F-21).
- Impact: An agent implementing `web-starter` from §3 may write `@RestControllerAdvice(basePackages = "${elioo.web.exception-handler.base-packages}")`, which silently matches no controllers and breaks routing error handling.
- Evidence: `guide/03-shared-modules.md:190,220`; `scripts/check-skill.sh:1053-1055` (`fail kit "$stack GlobalExceptionHandler sets basePackages: routing errors (no handler) never reach it"`).
- Suggested fix: Remove `elioo.web.exception-handler.base-packages` from §3 (and update P12's reference) so `GlobalExceptionHandler` has no package restriction, matching §8 and the kit.

### F-10: `guide/04-package-layout.md` still describes file appenders in `logback-spring.xml`, contradicting §7 (P43)
- Where: `skills/elioo-java-style/guide/04-package-layout.md:150` (contradicts `skills/elioo-java-style/RULES.md:130-131`, §7 P43)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`| logback-spring.xml | Console, JSON file and error file appenders (§7) |`" vs "`RULES.md:131`: No log files: no `LOG_DIR`, no file appender, no log volume; the coloured text form only under the `local` profile"
- Problem: §4's `src/main/resources` table still describes `logback-spring.xml` as having JSON file and error file appenders, which P43 explicitly abolished in favour of stdout-only JSON (with coloured text under `local`).
- Impact: An agent reading §4 while scaffolding a service or editing `logback-spring.xml` may add file appenders and `LOG_DIR`, violating §7 (P43).
- Evidence: `guide/04-package-layout.md:150` vs `RULES.md:130-131` (to be confirmed in `guide/07-logging.md`).
- Suggested fix: Change `guide/04-package-layout.md:150` to `JSON on stdout; coloured text under the \`local\` profile; no file appenders (§7)`.

### F-11: `guide/04-package-layout.md` hardcodes `kit/reactive/` and reactive class names in a stack-independent section
- Where: `skills/elioo-java-style/guide/04-package-layout.md:86` (also lines 23, 57–58, 92, 123, 125–126)
- Severity: Minor
- Category: stack-parity
- Confidence: verified
- Quote: "`Until the shared starters exist, a new project copies it from kit/common/src/main/java/{{rootPath}}/core/ and kit/reactive/src/main/java/{{rootPath}}/core/.`"
- Problem: §4 is a stack-shared section (no `### Reactive`/`### Servlet` split), yet line 86 instructs copying from `kit/reactive/` rather than `kit/<stack>/`, and the tree/tables list only reactive names (`WebClientConfig`, `R2dbcConfig`, `*R2dbcRepository`, `WebClient`) without noting the servlet equivalents (`RestClientConfig`, `JdbcConfig`, `*JdbcRepository`, `RestClient`).
- Impact: An agent on the servlet stack following §4 literally could copy reactive `core/` files or name repositories `*R2dbcRepository`.
- Evidence: `guide/04-package-layout.md:86` vs `SKILL.md:57,184` (`kit/common/` and `kit/<stack>/`).
- Suggested fix: Change `kit/reactive/` on line 86 to `kit/<stack>/`, and note servlet equivalents alongside the reactive examples in the §4 tree/tables.

### F-12: `VitalSign.create` example in `guide/05-naming-and-dependencies.md` passes `null` id instead of `Ids.newId()`
- Where: `skills/elioo-java-style/guide/05-naming-and-dependencies.md:77` (contradicts `guide/05-naming-and-dependencies.md:105` and `RULES.md:171`, §9 D10)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`return new VitalSign(null, patientId, type, value, …);`" vs "`create(…) is for new data: it applies the rule and makes a new id.`" (`guide/05:105`) and "`New ids are UUIDv7 from Ids.newId(), assigned by the domain's create(…)`" (`RULES.md:171`)
- Problem: The `VitalSign.create` sample passes `null` for `id`, contradicting both line 105 of the same file and §9 (D10), which require `create(…)` to assign a UUIDv7 via `Ids.newId()`.
- Impact: An agent copying the §5 domain example creates entities with `null` primary keys, breaking UUIDv7 assignment and `Persistable` inserts.
- Evidence: `guide/05-naming-and-dependencies.md:77,105`; `RULES.md:171`.
- Suggested fix: Change `null` to `Ids.newId()` in `guide/05-naming-and-dependencies.md:77`.

### F-13: `guide/05-naming-and-dependencies.md` naming table tells `*ResponseDto` to use `static from(domain)`, contradicting MapStruct rule (D9)
- Where: `skills/elioo-java-style/guide/05-naming-and-dependencies.md:9` (contradicts `guide/05-naming-and-dependencies.md:18,28,216`)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`| *RequestDto / *ResponseDto | application/port/in/dto/{request,response} | Wire shapes; Bean Validation on requests, static from(domain) on responses |`" vs "`Never: A mapper outside the two places above, or a hand-written mapping MapStruct could write.`" (`guide/05:28`) and "`Mappers are MapStruct interfaces: *EntityMapper ..., *ResponseMapper in application/mapper. (decided: D9)`" (`guide/05:216`)
- Problem: Line 9 still describes hand-written `static from(domain)` factory methods on response DTOs, which D9 replaced with MapStruct `*ResponseMapper` interfaces in `application/mapper`.
- Impact: An agent following the §5 naming table adds hand-written `static from(domain)` methods to response records, violating D9 and `SKILL.md:193` ("never a hand-written mapper MapStruct could write").
- Evidence: `guide/05-naming-and-dependencies.md:9,18,28,216`.
- Suggested fix: Update line 9 to remove `static from(domain) on responses` (e.g., `Wire shapes as records; Bean Validation on requests, mapped by *ResponseMapper`).

### F-14: §5 bans version suffixes on all classes without noting §16 event payload records (`*ChangedV1`)
- Where: `skills/elioo-java-style/guide/05-naming-and-dependencies.md:27,215` (contradicts `skills/elioo-java-style/guide/04-package-layout.md:127`, §16)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`A version suffix on a class (…V2). The package or the path says the version.`" / "`no class carries a version suffix.`" vs "`guide/04:127`: `{{Feature}}ChangedV1.java`"
- Problem: §5 states an absolute rule ("no class carries a version suffix"), whereas §4 and §16 name event payload records with a version suffix (`{{Feature}}ChangedV1`, `VitalSignChangedV1`).
- Impact: A reviewer or agent applying §5 literally flags §16 event records as violating §5.
- Evidence: `guide/05-naming-and-dependencies.md:27,215`; `guide/04-package-layout.md:127` (to be confirmed in `guide/16-messaging.md`).
- Suggested fix: Note the §16 event-payload record exception (`*V<n>` in `adapter/out/messaging/` and `adapter/in/messaging/dto/`) in §5.

### F-15: `guide/05-naming-and-dependencies.md` naming table has stale D4 reference ("the identity header") and reactive-only names
- Where: `skills/elioo-java-style/guide/05-naming-and-dependencies.md:7,13,15`
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`*Controller` ... `the identity header`" (line 7); "`*ClientAdapter` ... `WebClient` in `client/`" (line 13); "`*R2dbcRepository` + `*R2dbcRepositoryImpl`" (line 15)
- Problem: Line 7 still says controllers read "the identity header" instead of receiving `Caller` (decided: D4, §6). Lines 13 and 15 list only reactive names (`WebClient`, `*R2dbcRepository`) in the stack-shared naming table without their servlet counterparts (`RestClient`, `*JdbcRepository`).
- Impact: Minor contradiction with D4 ("identity never comes from a ... client-set header") and minor stack-parity gap in the shared table.
- Evidence: `guide/05-naming-and-dependencies.md:7,13,15` vs `RULES.md:90` and `SKILL.md:135`.
- Suggested fix: Change `the identity header` to `Caller`, and list `WebClient`/`RestClient` and `*R2dbcRepository`/`*JdbcRepository` in lines 13 and 15.

### F-16: Reactive `listOwn` controller sample in `guide/06-inbound.md` omits `doOnSuccess`/`doOnError` logging
- Where: `skills/elioo-java-style/guide/06-inbound.md:76-86` (contradicts `guide/06-inbound.md:34`, `RULES.md:115`)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`return useCase.listOwn(caller, type).collectList().map(readings -> ResponseEntity.ok(...));`" (no `doOnSuccess` / `doOnError`)
- Problem: The reactive `listOwn` example logs entry (`log.debug("GET /patient/vitals")`) but omits `.doOnSuccess(...)` and `.doOnError(...)`, violating §6 ("Log: entry at DEBUG, outcome at DEBUG, failure at DEBUG with `ErrorCodes.of(e)`") and §7 ("[reactive] Every reactive chain keeps `doOnSuccess`/`doOnError`"). By contrast, `recordOwn` (lines 69–70) and the servlet `listOwn` example (lines 491–495) both log outcome and error.
- Impact: An agent copying the reactive controller example omits outcome/error logging on GET/list endpoints.
- Evidence: `guide/06-inbound.md:34,69-70,76-86,491-495`; `RULES.md:115`.
- Suggested fix: Add `.doOnSuccess(response -> log.debug("GET /patient/vitals done: status={}", response.getStatusCode()))` and `.doOnError(e -> log.debug("GET /patient/vitals failed: error={}", ErrorCodes.of(e)))` to `listOwn`.

### F-17: Dangling spec section reference `(§5.7)` in `guide/06-inbound.md`
- Where: `skills/elioo-java-style/guide/06-inbound.md:255`
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`| C13 | Roles and accounts managed outside the services | Keycloak admin console | the role tool (§5.7) |`"
- Problem: `guide/00-how-to-use.md:7` defines `§<n>` as pointing to guide sections (`§5` is `guide/05-naming-and-dependencies.md`), which has no `5.7` subsection. `§5.7` is a leaked section number from a design spec rather than the guide or `platform/firebase/README.md`.
- Impact: An agent or reader looking for `§5.7` in `guide/05-naming-and-dependencies.md` finds nothing.
- Evidence: `guide/05-naming-and-dependencies.md` (read in full, no `5.7`); `guide/06-inbound.md:282` points to `platform/firebase/README.md` for the role tool.
- Suggested fix: Replace `(§5.7)` on line 255 with `(\`platform/firebase/README.md\`)`.

### F-18: Contradiction on `X-Subject-Ref`: "`userId` becomes `ref:<value>`" vs "Its value is never logged"
- Where: `skills/elioo-java-style/guide/06-inbound.md:351-354`, `skills/elioo-java-style/kit/reactive/src/main/java/{{rootPath}}/core/security/CallerContextFilter.java:56-60,114-135`, `skills/elioo-java-style/kit/servlet/src/main/java/{{rootPath}}/core/security/CallerContextFilter.java:50-53,114-116,146-154`, `skills/elioo-java-style/kit/servlet/src/main/java/{{rootPath}}/core/security/CallerBaggageFilter.java:48,55`, `skills/elioo-java-style/kit/common/src/main/resources/logback-spring.xml:38`
- Severity: Important
- Category: security
- Confidence: verified
- Quote: "`With an api-client token, the header ([A-Za-z0-9._-]{1,128}) names the person the client acts for: userId becomes ref:<value>, roles and tenant stay the token's; a malformed one is 400 FIELD_INVALID. From any other token it is ignored with one WARN. Its value is never logged.`" (`guide/06-inbound.md:351-354`); `caller = new Caller(ref, caller.roles(), caller.tenantId()); ... MDC.put(MDCKeys.USER_ID, userId);` (`CallerContextFilter.java:146,154` servlet; lines 114,121,132-135 reactive)
- Problem: On both stacks, a valid `X-Subject-Ref` on an `api-client` token sets `caller.userId()` to `ref:<value>`, which `CallerContextFilter` writes directly into MDC `userId` (printed on every JSON log line by `logback-spring.xml:38`) AND into outbound W3C `baggage` (`CallerBaggageFilter.java:48,55` / `ReactorBaggage.append` at reactive `CallerContextFilter.java:135`). Only the *rejected/ignored* header WARN omits the value. Stating "Its value is never logged" in `guide/06-inbound.md` and `CallerContextFilter` Javadoc contradicts the actual happy-path logging and baggage propagation.
- Impact: Developers and API-client integrators reading "Its value is never logged" may pass PII or sensitive identifiers in `X-Subject-Ref` believing it is scrubbed, when in fact `ref:<value>` is logged on every log line and forwarded in W3C `baggage`.
- Evidence: Direct inspection of `guide/06-inbound.md:351-354`, `CallerContextFilter.java` (reactive:56-60,114-135; servlet:50-53,114-116,146-154), `CallerBaggageFilter.java:48,55`, and `logback-spring.xml:38`.
- Suggested fix: Clarify in `guide/06-inbound.md` and `CallerContextFilter` Javadoc that the *rejected or ignored* header value is never logged, and state explicitly that a valid `X-Subject-Ref` must be an opaque identifier (never PII) because `ref:<value>` becomes `userId` in MDC logs and W3C baggage.

### F-19: `listOwn` samples put `VitalType` enum in URL query string (`?type=...`), in tension with P33/P32
- Where: `skills/elioo-java-style/guide/06-inbound.md:78`, `skills/elioo-java-style/guide/06-inbound.md:481` (vs `guide/06-inbound.md:513`, `RULES.md:120`)
- Severity: Minor
- Category: consistency
- Confidence: likely
- Quote: "`@RequestParam("type") VitalType type`" vs "`No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body.`" (`guide/06:513`) and "`No field of a health record is logged except its ids, enums included (type, severity, category)`" (`RULES.md:120`)
- Problem: P32 classifies health-record enums including `type` as health data that must not be logged, and P33 forbids health data in URL paths or query strings because URLs reach access logs and browser history. Yet both `listOwn` examples accept `@RequestParam("type") VitalType type` in the query string. (To be cross-checked against P32 and P33 in `decisions.md`.)
- Impact: Agents see an example that contradicts the strict reading of P32 + P33 and may put health-record enums in query strings on new endpoints.
- Evidence: `guide/06-inbound.md:78,481,513`; `RULES.md:120`.
- Suggested fix: Either clarify in P33/§6 whether non-identifying filter enums (like `VitalType`) are allowed in query strings (or not), or align the `listOwn` example with the rule.

### F-20: Example log output in `guide/07-logging.md` prints `type=BLOOD_PRESSURE` beside `patientId`, directly violating P32
- Where: `skills/elioo-java-style/guide/07-logging.md:105` (contradicts `guide/07-logging.md:45-46,118-121,389`)
- Severity: Important
- Category: security
- Confidence: verified
- Quote: "`WARN  VitalSignService             Vital sign rejected: patientId=8d2c…, type=BLOOD_PRESSURE, code=VITAL_VALUE_SHAPE_INVALID`" vs "`Any field of a health record other than its ids is a value, enums included: type=BLOOD_PRESSURE, severity=SEVERE, category=DRUG beside a patient id say what is wrong with that person (accepted: P32).`" (`guide/07-logging.md:118-121`)
- Problem: The "What one request prints" example on line 105 still includes `type=BLOOD_PRESSURE` next to `patientId=8d2c…`, even though the code snippet on lines 45–46 omits `type` and lines 118–121 explicitly cite `type=BLOOD_PRESSURE` beside a patient id as forbidden PHI (P32).
- Impact: An agent scanning the example log output may copy the pattern and log health-record enums alongside patient IDs.
- Evidence: `guide/07-logging.md:45-46,105,118-121,389`.
- Suggested fix: Remove `type=BLOOD_PRESSURE, ` from line 105 so it matches line 45 (`Vital sign rejected: patientId=8d2c…, code=VITAL_VALUE_SHAPE_INVALID`).

### F-21: §3's `elioo.web.exception-handler.base-packages` contradicts §8's "with no package restriction"
- Where: `skills/elioo-java-style/guide/03-shared-modules.md:190,220` (`RULES.md:39`) vs `skills/elioo-java-style/guide/08-errors-and-responses.md:77-78`
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`guide/03:190`: `elioo.web.exception-handler.base-packages=com.elioo.healthrecord`" / "`guide/03:220`: `the handler's base package and problem URL are properties. (accepted: P12)`" vs "`guide/08:77-78`: `One GlobalExceptionHandler (@RestControllerAdvice, with no package restriction, so routing errors with no handler reach it too)`"
- Problem: §3 (P12) requires the handler's base package to be configured via property `elioo.web.exception-handler.base-packages`, whereas §8 explicitly mandates `@RestControllerAdvice` with *no* package restriction so that routing errors with no matched handler (e.g. 404/405) reach it. (Also see F-9: `@RestControllerAdvice(basePackages = ...)` does not resolve property placeholders anyway.)
- Impact: An agent building `web-starter` from §3 adds a package restriction that breaks 404/405 envelope handling required by §8 (`ErrorResponseIntegrationTest`).
- Evidence: `guide/03-shared-modules.md:190,220` vs `guide/08-errors-and-responses.md:77-78`.
- Suggested fix: Remove `elioo.web.exception-handler.base-packages` from §3 (and amend P12 in `decisions.md`), keeping only `elioo.web.problem-base-uri` as a property.

### F-22: `VitalSignEntity` sample in `guide/09-persistence.md` implements `BaseEntity` instead of `OwnedEntity` (will not compile with `OwnedRepository`)
- Where: `skills/elioo-java-style/guide/09-persistence.md:79` (contradicts `guide/09-persistence.md:12,398,451,610,688`)
- Severity: Important
- Category: correctness
- Confidence: verified
- Quote: "`public class VitalSignEntity implements BaseEntity`" vs "`public interface OwnedRepository<T extends OwnedEntity>`" (`guide/09:398,610`) and "`public interface VitalSignR2dbcRepository extends OwnedRepository<VitalSignEntity>`" (`guide/09:451,688`)
- Problem: `VitalSignEntity` is shown implementing `BaseEntity` rather than `OwnedEntity`, even though `VitalSignR2dbcRepository` and `VitalSignJdbcRepository` both extend `OwnedRepository<VitalSignEntity>` whose type bound is `T extends OwnedEntity`.
- Impact: Code written from the §9 entity example fails to compile against `OwnedRepository` (and would violate `owned_entities_use_owned_repositories` if switched to `GenericRepository`).
- Evidence: `guide/09-persistence.md:79,398,451,610,688`.
- Suggested fix: Change `implements BaseEntity` on line 79 to `implements OwnedEntity` (and note `BaseEntity` is for entities with no owner).

### F-23: Reactive `create` adapter sample in `guide/09-persistence.md` bypasses MapStruct and wraps `DataIntegrityViolationException` as `DATABASE_ERROR`
- Where: `skills/elioo-java-style/guide/09-persistence.md:145-151` (contradicts `guide/09-persistence.md:131-132,225-241,752-768`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`return repository.save(toEntity(vitalSign)).map(this::toDomain).doOnSuccess(...).doOnError(e -> log.error(...)).onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, ...));`"
- Problem: The reactive adapter sample calls hand-written `toEntity`/`this::toDomain` instead of `mapper.toEntity`/`mapper::toDomain` (D9), and its unconditional `doOnError(log.error)` + `onErrorMap(DATABASE_ERROR)` does not handle `DataIntegrityViolationException` -> `CONFLICT` (P17) or pass through `AppException` as the servlet sample on lines 752–768 does.
- Impact: An agent copying the reactive persistence adapter sample skips MapStruct and logs constraint violations at ERROR with the driver exception (potentially leaking row values per P17).
- Evidence: `guide/09-persistence.md:131-132,145-151,225-241,752-768`.
- Suggested fix: Update lines 146–150 to use `mapper.toEntity` / `mapper::toDomain`, map `DataIntegrityViolationException` to `CONFLICT` before logging ERROR, and pass `AppException` through.

### F-24: Stale future-tense reference in `guide/09-persistence.md` ("its own section comes with the messaging kit")
- Where: `skills/elioo-java-style/guide/09-persistence.md:340-341`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote: "`(messaging, the other half of P45; its own section comes with the messaging kit)`"
- Problem: The messaging section already exists as §16 (`guide/16-messaging.md`).
- Impact: Minor stale cross-reference; does not point the agent to §16.
- Evidence: `skills/elioo-java-style/guide/16-messaging.md` exists.
- Suggested fix: Replace with `(messaging, §16)`.

### F-25: `databaseRefusesWrongShape` integration-test samples in `guide/11-tests.md` fail before reaching `vital_sign_shape_chk`
- Where: `skills/elioo-java-style/guide/11-tests.md:150-161`, `skills/elioo-java-style/guide/11-tests.md:259-270` (contradicts `guide/10-liquibase.md:126-145`)
- Severity: Important
- Category: correctness
- Confidence: verified
- Quote: "`INSERT INTO health_record.vital_sign (id, patient_id, type, value, secondary_value, unit, measured_at) VALUES ('x', :p, 'PULSE', 72, 1, 'bpm', now())`" (lines 154–155) and "`VALUES (:id, :p, 'PULSE', 72, 1, 'bpm', now())`" (lines 263–264)
- Problem: In §10 (`guide/10-liquibase.md:127-137`), `id` is `uuid NOT NULL` and `created_by`, `created_at`, `updated_by`, `updated_at` are `NOT NULL` with no default (D11). Both samples omit the four NOT NULL audit columns, and the reactive sample also passes `'x'` for `uuid id` and `String` for `patientId`. PostgreSQL rejects the statement for invalid UUID syntax or NOT NULL violation before checking `vital_sign_shape_chk`, so `hasMessageContaining("vital_sign_shape_chk")` fails.
- Impact: An agent copying the constraint-test pattern from §11 writes failing integration tests (and violates §11's own "fail for the right reason" guard).
- Evidence: `guide/10-liquibase.md:126-145` vs `guide/11-tests.md:150-161,259-270`.
- Suggested fix: Include `created_by, created_at, updated_by, updated_at` with non-null values in both `INSERT` statements, and use `UUID` (`UUID.randomUUID()` / `Ids.newId()`) for `id` and `patientId` in the reactive sample.

### F-26: `VitalSignControllerTest` sample in `guide/11-tests.md` omits `IdempotencyWebConfig`, `Idempotency-Key` header, and 3rd `recordOwn` parameter
- Where: `skills/elioo-java-style/guide/11-tests.md:226-251` (contradicts `guide/06-inbound.md:232-233,458-468`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`@Import({SecurityConfig.class, SecurityErrorWriter.class, CallerWebConfig.class, GlobalExceptionHandler.class, ClockConfig.class, LoggingConfig.class})`" and "`verify(useCase, never()).recordOwn(any(), any());`"
- Problem: In §6, `POST /api/v2/health-record/patient/vitals` is an idempotent create endpoint taking `IdempotencyKey` (3-arg `useCase.recordOwn`), and `guide/06-inbound.md:232-233` states: "A controller test that reaches a marked route imports `IdempotencyWebConfig` and sends the header." The §11 servlet controller test omits `IdempotencyWebConfig`, omits the `Idempotency-Key` header, and verifies a 2-arg `recordOwn`.
- Impact: An agent copying the §11 controller test for a create endpoint gets a parameter resolution failure or 400 `FIELD_REQUIRED` on `Idempotency-Key` instead of testing the body validation path.
- Evidence: `guide/06-inbound.md:232-233,458-468` vs `guide/11-tests.md:226-251`.
- Suggested fix: Add `IdempotencyWebConfig.class` to `@Import`, add `.header("Idempotency-Key", "test-key-1")` to the request, and pass `any()` as the third argument to `recordOwn`.

### F-27: `rest.http` create request in `guide/12-build-and-ship.md` omits required `Idempotency-Key` header
- Where: `skills/elioo-java-style/guide/12-build-and-ship.md:345-352` (contradicts `guide/06-inbound.md:54-60,201-204,524`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`POST http://localhost:8080/api/v2/health-record/patient/vitals` ... `Authorization: Bearer ...` `client-request-id: local-{{$uuid}}`" (no `Idempotency-Key` header)
- Problem: In §6 (P44), `POST /api/v2/health-record/patient/vitals` is a marked create endpoint that requires `Idempotency-Key`; omitting it returns 400 `FIELD_REQUIRED`. The §12 `rest.http` example sends `client-request-id` but no `Idempotency-Key`.
- Impact: Running the sample `rest.http` request against the sample service fails with 400 `FIELD_REQUIRED`, and agents copying `rest.http` omit `Idempotency-Key` on create requests.
- Evidence: `guide/06-inbound.md:54-60,201-204,524` vs `guide/12-build-and-ship.md:345-352`.
- Suggested fix: Add `Idempotency-Key: {{$uuid}}` to the `POST` request in `guide/12-build-and-ship.md:349`.

### F-28: `guide/14-decisions.md` has wrong relative path ("next to this file") and stale proposal list (stops at P18)
- Where: `skills/elioo-java-style/guide/14-decisions.md:3-5`
- Severity: Minor
- Category: docs
- Confidence: verified
- Quote: "`` `decisions.md`, next to this file, records every proposed improvement and Tanvir's verdict: P1–P7, P9–P14 and P16–P18 accepted; P8 rejected; P15 superseded by D18. ``"
- Problem: `decisions.md` is in the skill root (`../decisions.md`, next to `SKILL.md`), not inside `guide/` next to `14-decisions.md`. Additionally, the enumerated list stops at P18 even though proposals now go through P52 (including P31 rejected, etc.).
- Impact: Minor path error for an agent following `guide/14-decisions.md` literally, and a stale list that will keep drifting whenever proposals are decided.
- Evidence: `skills/elioo-java-style/decisions.md` vs `skills/elioo-java-style/guide/14-decisions.md`; `RULES.md` cites up to P52.
- Suggested fix: Change `next to this file` to `next to SKILL.md` (`../decisions.md`) and drop the hardcoded P1–P18 enumeration in favour of pointing readers to `decisions.md` directly.

### F-29: `@Unreleased` sample in `guide/15-feature-flags.md` puts a clinical reading value in a URL query parameter, violating §6 (P33)
- Where: `skills/elioo-java-style/guide/15-feature-flags.md:100-102` (contradicts `guide/06-inbound.md:513`, `RULES.md:83`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`@GetMapping("/api/v1/meds/patient/rounded-readings") public ResponseEntity<ApiResponse<RoundedReadingResponseDto>> round(@RequestParam("value") BigDecimal value)`"
- Problem: The sample endpoint passes a clinical reading `value` as a URL query parameter, violating §6 (P33): "No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body."
- Impact: Minor bad example that contradicts P33.
- Evidence: `guide/15-feature-flags.md:100-102` vs `guide/06-inbound.md:513`.
- Suggested fix: Change the sample to take an id (`@PathVariable UUID readingId`) or use `@PostMapping` with `@Valid @RequestBody`.

### F-30: `elioo.tenancy.issuer-base` ignores `jwk-set-uri` for the shared issuer, conflicting with §6's behind-the-gateway JWK setup
- Where: `skills/elioo-java-style/guide/18-tenancy.md:74-76`, `skills/elioo-java-style/kit/reactive/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionConfig.java:49-62`, `skills/elioo-java-style/kit/servlet/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionConfig.java:52-65` (in tension with `skills/elioo-java-style/guide/06-inbound.md:163,268,329`)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote: "`On that path the kit builds the shared issuer's decoder itself, so Boot's jwk-set-uri and jws-algorithms for the shared issuer are not used.`" (`guide/18-tenancy.md:74-76`); `NimbusReactiveJwtDecoder.withIssuerLocation(issuer).build()` (`kit/reactive/.../TenantAdmissionConfig.java:55`); `NimbusJwtDecoder.withIssuerLocation(issuer).build()` (`kit/servlet/.../TenantAdmissionConfig.java:58`) vs `guide/06:329`: "`A service behind the gateway sets jwk-set-uri to Keycloak's internal address, and issuer-uri to the public one, so keys are fetched inside the cluster while iss is still checked against the public issuer`"
- Problem: §6 recommends setting `jwk-set-uri` to Keycloak's internal cluster URL while keeping `issuer-uri` as the public issuer. Under `realm`-mode tenancy (`elioo.tenancy.issuer-base` set), `TenantAdmissionConfig` on both stacks builds decoders solely with `withIssuerLocation(issuer)` and ignores `spring.security.oauth2.resourceserver.jwt.jwk-set-uri`, forcing in-cluster services to fetch JWKs from the external public issuer URL (which may be blocked by egress/NetworkPolicy or hairpin NAT).
- Impact: A service deployed behind the gateway with `realm`-mode tenancy fails to fetch JWKs (503 `DOWNSTREAM_UNAVAILABLE`) for both the shared issuer and tenant realms if pods cannot reach the public issuer URL directly.
- Evidence: `guide/18-tenancy.md:74-76` vs `guide/06-inbound.md:163,268,329`; verified in `TenantAdmissionConfig.java` (reactive:49-62, servlet:52-65).
- Suggested fix: Either honour `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` for the shared issuer (and an optional internal base URL for tenant realms) in `TenantAdmissionConfig`, or explicitly warn in §6 and §18 that `jwk-set-uri` is ignored when `elioo.tenancy.issuer-base` is configured.

### F-31: `docker-compose.yml` example in `guide/12-build-and-ship.md` omits `wal_level=logical` required by §10/§19 (P52 R17)
- Where: `skills/elioo-java-style/guide/12-build-and-ship.md:127-138` (contradicts `guide/10-liquibase.md:100-101`, `guide/19-analytics.md:77-80`, `decisions.md:1214`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`guide/19:77-78`: `Postgres 17 or later with wal_level=logical on every service database (R17: the kit's compose files set it, so joining analytics needs no restart).`" vs `guide/12:127-138` (`postgres:17-alpine` with no `command` setting `wal_level=logical` or `max_slot_wal_keep_size`)
- Problem: §10, §19, and P52 R17 state that the kit's compose files configure `wal_level=logical` (and `max_slot_wal_keep_size=1GB`), but the `docker-compose.yml` snippet in §12 omits it. (To be checked against `kit/{reactive,servlet}/docker-compose.yml` in Phase 2.)
- Impact: An agent copying `docker-compose.yml` from §12 instead of `kit/` produces a Postgres container that cannot run CDC without a restart/reconfig.
- Evidence: `guide/12-build-and-ship.md:127-138` vs `guide/19-analytics.md:77-80` and `decisions.md:1214`.
- Suggested fix: Add `command: ["postgres", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=1GB"]` (matching the kit's compose files) to the `postgres` service in `guide/12-build-and-ship.md`.

### F-32: `templates/README.md` cites `GUIDE §10` instead of `GUIDE §18` for tenancy
- Where: `skills/elioo-java-style/templates/README.md:176`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote: "`A service that serves tenants (kit/{common,<stack>}/tenancy/, GUIDE §10, accepted: P51)`"
- Problem: Tenancy is §18 (`guide/18-tenancy.md`), whereas §10 is Liquibase.
- Impact: Minor wrong section pointer.
- Evidence: `templates/README.md:176`; `guide/18-tenancy.md`.
- Suggested fix: Change `GUIDE §10` to `GUIDE §18` (or `GUIDE §10, §18`).

### F-33: `getOwn` in `{{Feature}}Service` templates omits success logging (and reactive `doOnSuccess`)
- Where: `skills/elioo-java-style/templates/reactive/main/application/service/{{Feature}}Service.java:98-108`, `skills/elioo-java-style/templates/servlet/main/application/service/{{Feature}}Service.java:105-119` (vs `RULES.md:114-115`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`return resolve{{Owner}}(caller).flatMap(...).map(responseMapper::toDto).doOnError(...);`" (no `doOnSuccess` / success log)
- Problem: §7 (`RULES.md:114-115`) requires every layer to log entry, success, and failure, and reactive chains to keep `doOnSuccess`/`doOnError`. While `create` and `listOwn` log their success outcomes, `getOwn` on both stacks omits the success log line.
- Impact: Agents copying the service template omit success logging on `getOwn`-style read methods.
- Evidence: `templates/reactive/.../{{Feature}}Service.java:98-108`, `templates/servlet/.../{{Feature}}Service.java:105-119` vs `RULES.md:114-115`.
- Suggested fix: Add `.doOnSuccess(found -> log.debug("Read {{featureCamel}}: id={}", found.id()))` on reactive and `log.debug("Read {{featureCamel}}: id={}", found.id())` on servlet.

### F-34: Reactive `{{Feature}}PersistenceAdapter` read methods wrap `AppException` into `DATABASE_ERROR` instead of passing it through like servlet
- Where: `skills/elioo-java-style/templates/reactive/main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java:56-57,65-66` (vs `templates/servlet/.../{{Feature}}PersistenceAdapter.java:77-82,91-96` and reactive `create` lines 45–48)
- Severity: Minor
- Category: stack-parity
- Confidence: verified
- Quote: "`.doOnError(e -> log.error(...)).onErrorMap(e -> new AppException(ErrorCode.DATABASE_ERROR, ...));`" (missing `e -> !(e instanceof AppException)`)
- Problem: The reactive `create` method and all three servlet adapter methods preserve `AppException` (so base-layer `FIELD_INVALID` errors from unmapped sort/criteria keys pass through as 400). The reactive read methods unconditionally log ERROR and remap every exception to 500 `DATABASE_ERROR`.
- Impact: An agent copying the reactive read pattern for a paged/criteria query (`selectOwnedByCriteria`) turns base-layer 400 `FIELD_INVALID` errors into 500 `DATABASE_ERROR`.
- Evidence: `templates/reactive/.../{{Feature}}PersistenceAdapter.java:45-48,56-57,65-66` vs `templates/servlet/.../{{Feature}}PersistenceAdapter.java:77-82,91-96`.
- Suggested fix: Guard `doOnError` and `onErrorMap` in reactive read methods with `e -> !(e instanceof AppException)`, matching `create` and the servlet twin.

### F-35: `{{Feature}}Handler` omits `doOnSuccess` in `listOwn`/`getOwn` and logs `WARN` in `validate`
- Where: `skills/elioo-java-style/templates/reactive/functional/adapter/in/handler/{{Feature}}Handler.java:60-79,105` (vs `guide/06-inbound.md:34`, `guide/07-logging.md:20`, `RULES.md:96,115`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`listOwn` / `getOwn` end with `.doOnError(...)` (no `doOnSuccess`); line 105: `log.warn(\"{{Feature}} request rejected: field={}, code={}\", field, ErrorCode.FIELD_INVALID);`"
- Problem: §6 and §7 state that controllers and handlers log at DEBUG only and every reactive chain keeps `doOnSuccess`/`doOnError`. `listOwn` and `getOwn` omit `doOnSuccess`, and `validate` logs at `WARN`, which duplicates the `WARN` that `GlobalExceptionHandler` logs for the resulting 400.
- Impact: Functional handlers copied from the template omit success DEBUG logs and emit duplicate WARN lines on validation failure.
- Evidence: `templates/reactive/functional/adapter/in/handler/{{Feature}}Handler.java:60-79,105` vs `guide/07-logging.md:20`, `RULES.md:96,115`.
- Suggested fix: Add `.doOnSuccess(response -> log.debug(...))` to `listOwn` and `getOwn`, and lower line 105 from `log.warn` to `log.debug`.

### F-36: No reactive `{{Remote}}ClientAdapterTest.java` template (stack parity gap with servlet)
- Where: `skills/elioo-java-style/templates/servlet/test/adapter/out/api/{{Remote}}ClientAdapterTest.java` (absent under `templates/reactive/test/adapter/out/api/`)
- Severity: Minor
- Category: stack-parity
- Confidence: verified
- Quote: "`templates/README.md:114`: `servlet | test/adapter/out/api/{{Remote}}ClientAdapterTest.java`"
- Problem: §11 (P6) requires WireMock tests covering timeout and open-circuit paths for outbound HTTP adapters on both stacks. The servlet template set provides `{{Remote}}ClientAdapterTest.java` proving timeout, connection release, open circuit, and no error-body logging, while the reactive template set has no counterpart.
- Impact: Agents scaffolding a reactive outbound HTTP adapter have no WireMock test template to copy.
- Evidence: Directory listing of `templates/reactive/test/` vs `templates/servlet/test/`; `templates/README.md:114`.
- Suggested fix: Add a reactive `templates/reactive/test/adapter/out/api/{{Remote}}ClientAdapterTest.java` using `StepVerifier` and WireMock against the reactive kit's `WebClient.Builder`.

### F-37: `ReportRefreshJob` and `RawLagGauge` omit `@NotMigrating` despite §10/§18 requiring it on scheduled jobs
- Where: `skills/elioo-java-style/templates/reactive/analytics/main/adapter/in/schedule/ReportRefreshJob.java:34-37`, `skills/elioo-java-style/templates/servlet/analytics/main/adapter/in/schedule/ReportRefreshJob.java:27-31`, `skills/elioo-java-style/templates/reactive/analytics/main/adapter/out/persistence/RawLagGauge.java:41-43`, `skills/elioo-java-style/templates/servlet/analytics/main/adapter/out/persistence/RawLagGauge.java:41-43` (vs `guide/10-liquibase.md:48`, `guide/18-tenancy.md:243-244`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`guide/18:243-244`: `@NotMigrating on a @Bean method (or configuration class) keeps a scheduled job, a lifecycle or a runner out of such a run; the kit's own carry it, a service puts it on its own.`"
- Problem: Neither `ReportRefreshJob` (which also carries `@EnableScheduling`) nor `RawLagGauge` (which has an `@Scheduled(fixedRateString = ...)` with no initial delay) is annotated with `@NotMigrating`. Although `MigrateModeEnvironment` sets `spring.main.lazy-initialization=true`, any non-lazy reference or eager bean post-processor would start the scheduler during `--elioo.migrate=deploy`, and the template omits the explicit guard §10 and §18 require.
- Impact: Agents copying the analytics service template do not see `@NotMigrating` on scheduled jobs, and a migrate run could schedule `RawLagGauge` against a database whose `raw` schema is still being migrated.
- Evidence: `ReportRefreshJob.java` and `RawLagGauge.java` (both stacks) vs `guide/10-liquibase.md:48`, `guide/18-tenancy.md:243-244`.
- Suggested fix: Annotate `ReportRefreshJob` and `RawLagGauge` with `@NotMigrating` on both stacks.

### F-38: `TenantDataR2dbcRepositoryImpl` runs `DELETE` inside `concatMap` over an uncollected `Flux` on the same R2DBC transaction connection
- Where: `skills/elioo-java-style/templates/reactive/analytics/tenancy/main/adapter/out/persistence/repository/TenantDataR2dbcRepositoryImpl.java:49-53` (vs `guide/16-messaging.md:161-164`)
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote: "`.thenMany(Flux.defer(() -> databaseClient.sql(TABLES).map(...).all())).concatMap(table -> databaseClient.sql(\"DELETE FROM \" + table + \" WHERE tenant_id = :slug\")...)`"
- Problem: In R2DBC, a transaction shares one connection; issuing a `DELETE` while the `SELECT` from `information_schema.columns` is still streaming relies on the driver's read-ahead buffer (256 rows) having drained the `SELECT` before the first `DELETE` runs. §16 explicitly warns against this pattern and requires `.collectList()` before issuing writes on the same transactional connection.
- Impact: Works while the analytics database has fewer than 256 tenant tables, but risks hanging if table count exceeds the driver's prefetch window or if `prefetch` is lowered.
- Evidence: `TenantDataR2dbcRepositoryImpl.java:49-53` vs `guide/16-messaging.md:161-164`.
- Suggested fix: Add `.collectList().flatMapMany(Flux::fromIterable)` after `.all()` before `.concatMap(...)`.



### F-39: `BaseDomain` Javadoc says `id` is "null until the object is stored", contradicting D10 (`Ids.newId()` in domain factory)
- Where: `skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/base/BaseDomain.java:6` (related to F-12)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: `"What every domain object has (GUIDE §5, §9): an id, null until the object is stored."`
- Problem: Decision D10 (and `templates/common/main/domain/{{Feature}}.java:58`) assigns a UUIDv7 via `Ids.newId()` in the domain factory before persistence, so `id` is never null on a created domain object.
- Impact: Misleads agents reading `BaseDomain` into passing `null` for `id` in domain factories (as `guide/05-naming-and-dependencies.md:77` also mistakenly did in F-12).
- Evidence: `templates/common/main/domain/{{Feature}}.java:58` assigns `Ids.newId()` in `create(...)`; `decisions.md` D10 mandates app-generated UUIDv7 before persistence.
- Suggested fix: Update the Javadoc to say: `an id, generated in the domain factory via Ids.newId() (decided: D10).`


### F-40: `FlagDocument.forService` drops all `tenant.<slug>.<feature>` properties (and `FlagsProperties.localFlags` misclassifies them as features), breaking per-tenant feature-flag overrides
- Where: `skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/flags/FlagDocument.java:125-135`, `skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/flags/TenantFlagProperty.java:14-22`, `skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/flags/FlagEngine.java:132-141`, `skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/flags/FlagsProperties.java:59-71`
- Severity: Important
- Category: correctness
- Confidence: verified
- Quote:
  - `FlagDocument.java:127-133`: `String prefix = service + "."; ... if (name.startsWith(prefix)) { own.put(name, value); }`
  - `TenantFlagProperty.java:14,21`: `private static final String PREFIX = "tenant."; return PREFIX + tenantId + "." + feature;`
  - `FlagEngine.java:136-140`: `String name = TenantFlagProperty.name(caller.tenantId(), feature); if (!ff4j.getPropertiesStore().existProperty(name)) { return Optional.empty(); }`
  - `FlagsProperties.java:64-68`: `if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) { features.put(name, ...); } else { properties.put(name, value); }`
- Problem:
  1. Per-tenant flag overrides are stored in ff4j's property store as `tenant.<slug>.<feature>` (`TenantFlagProperty.java:20-22`) and read from `ff4j.getPropertiesStore()` by `FlagEngine.tenantOverride` (`FlagEngine.java:136-140`). However, `FlagDocument.forService` only retains properties starting with `<service>.` (`FlagDocument.java:127-133`), silently discarding every `tenant.<slug>.<feature>` property fetched from the flags server.
  2. In local mode (`elioo.flags.enabled=false`), `FlagsProperties.localFlags()` classifies every `"true"`/`"false"` entry as an ff4j `Feature` rather than a `Property`, so `elioo.flags.local.[tenant.<slug>.<feature>]=true|false` is also never placed into `properties` and is never seen by `FlagEngine.tenantOverride`.
- Impact: Per-tenant feature flag overrides (`tenant.<slug>.<feature>`, §15 / §18 / P51 R11) silently do nothing when refreshed from the flags server or configured via `elioo.flags.local.*`; every tenant gets the global flag state instead of its override.
- Evidence: Direct inspection of `FlagDocument.forService`, `TenantFlagProperty`, `FlagEngine.tenantOverride`, and `FlagsProperties.localFlags` above. Confirmed on both stacks: `kit/reactive/.../core/flags/ReactiveFlagRefresher.java:181-182` and `kit/servlet/.../core/flags/ServletFlagRefresher.java:129-130` both pass fetched properties through `FlagDocument.forService(...)`.
- Suggested fix:
  1. In `FlagDocument.forService`, keep properties whose name starts with `service + "."` OR starts with `"tenant."` and whose `<feature>` suffix is in `all.features().keySet()` (e.g., `TenantFlagProperty.isForAny(name, all.features().keySet())`).
  2. In `FlagsProperties.localFlags()`, place any key starting with `tenant.` into `properties` instead of `features`.


### F-41: `TenantRecordInterceptor` intercepts `TenantRemovedListener` on `platform.tenant.v1` and dead-letters removed-tenant records, so analytics never deletes a removed tenant's data
- Where: `skills/elioo-java-style/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenancyConfig.java:166-169`, `skills/elioo-java-style/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantListenerFactories.java:28-30`, `skills/elioo-java-style/kit/common/tenancy/src/main/java/{{rootPath}}/core/tenancy/TenantRecordInterceptor.java:60-78`, `skills/elioo-java-style/templates/reactive/analytics/tenancy/main/adapter/in/messaging/TenantRemovedListener.java:58`, `skills/elioo-java-style/templates/servlet/analytics/tenancy/main/adapter/in/messaging/TenantRemovedListener.java:58`, `skills/elioo-java-style/templates/reactive/analytics/tenancy/integrationTest/TenantRemovedIntegrationTest.java:17-19,68`, `skills/elioo-java-style/templates/servlet/analytics/tenancy/integrationTest/TenantRemovedIntegrationTest.java:17-19,68`
- Severity: Critical
- Category: security
- Confidence: verified
- Quote:
  - `TenantListenerFactories.java:28-30`: `if (bean instanceof AbstractKafkaListenerContainerFactory factory) { ... factory.setRecordInterceptor(own == null ? interceptor : new CompositeRecordInterceptor(interceptor, own)); }`
  - `TenantRecordInterceptor.java:63-75`: `Header header = record.headers().lastHeader(CloudEventHeaders.TENANT_ID); ... if (tenant == null || !SLUG.matcher(tenant).matches()) { throw new MissingTenantException(); } ... if (directory.get().find(tenant).filter(known -> known.status() == TenantStatus.REMOVED).isPresent()) { throw new RemovedTenantException(); }`
  - `TenantRemovedListener.java:58`: `@KafkaListener(topics = TOPIC, groupId = GROUP)` (where `TOPIC = "platform.tenant.v1"`)
- Problem: `TenancyConfig` (`@ConditionalOnProperty("elioo.tenancy.enabled")`) registers `TenantListenerFactories` for all tenanted services, including `isolation=rls` analytics services. `TenantListenerFactories` attaches `TenantRecordInterceptor` to every `AbstractKafkaListenerContainerFactory`. When `TenantRemovedListener` consumes `platform.tenant.v1` through Spring Kafka's container, `TenantRecordInterceptor` rejects the record twice over before the listener runs: (1) if the record lacks a `tenant-id` header, it throws `MissingTenantException`, and (2) even if `tenant-id` is present, once `KafkaTenantSource` updates `TenantDirectory` with `status=removed`, `TenantRecordInterceptor` throws `RemovedTenantException`. Both exceptions are non-retryable in `DeadLetters` (`DeadLetters.java:125`) and immediately dead-lettered. `TenantRemovedIntegrationTest` never caught this because it invokes `listener.on(...)` directly in Java without starting a Kafka listener container.
- Impact: In production, an analytics service with tenancy enabled will dead-letter `platform.tenant.v1` records instead of invoking `TenantRemovedListener`, so removed tenants' rows in `raw.*`, `report.*_src`, and `report.*` are never deleted (violating §19 / P52 R19 tenant offboarding / data erasure).
- Evidence: Direct inspection of `TenancyConfig.java:166-169`, `TenantListenerFactories.java:28-30`, `TenantRecordInterceptor.java:60-78`, `DeadLetters.java:125`, `TenantRemovedListener.java:58`, and `TenantRemovedIntegrationTest.java:17-19,68`.
- Suggested fix: Either (a) exempt platform-level topics (such as `platform.tenant.v1` or `platform.*`) from `TenantRecordInterceptor` (or allow opting out via a dedicated untenant-intercepted container factory / topic allowlist), or (b) drive tenant removal in analytics from `TenantDirectory.onChange(...)` (or a dedicated `KafkaConsumer` like `TenantCommandListener`) instead of `@KafkaListener` on the tenant-intercepted container factory. Also add a real Kafka container integration test for `TenantRemovedListener`.


### F-42: Tenancy & analytics SQL use unquoted `app_{{service}}` / `migrator_{{service}}`, breaking on any hyphenated service name (e.g., `health-record`), while `TopicName` forbids underscores
- Where: `skills/elioo-java-style/kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql:20-63`, `skills/elioo-java-style/kit/common/tenancy/src/main/resources/db/changelog/platform/create-outbox-event-table.sql:31,36`, `skills/elioo-java-style/kit/common/tenancy/src/main/resources/db/changelog/platform/create-idempotency-key-table.sql:29,34`, `skills/elioo-java-style/kit/common/analytics/src/main/resources/db/analytics/bootstrap-analytics.sql:35-63`, `skills/elioo-java-style/kit/common/tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/TenancySql.java:55-60,297`, `skills/elioo-java-style/kit/common/messaging/src/main/java/{{rootPath}}/core/messaging/TopicName.java:16`
- Severity: Important
- Category: correctness
- Confidence: verified
- Quote:
  - `bootstrap.sql:21`: `CREATE ROLE app_{{service}} LOGIN;`
  - `TenancySql.java:297`: `if (!service.matches("[a-z][a-z0-9_]{0,40}"))`
  - `TopicName.java:16`: `private static final String NAME = "[a-z][a-z0-9-]*";`
- Problem: `{{service}}` is the service's kebab-case URL / `spring.application.name` / Kafka topic prefix (e.g., `health-record`, which `TopicName` requires to match `[a-z][a-z0-9-]*` with no underscores). Yet `bootstrap.sql`, `create-outbox-event-table.sql`, `create-idempotency-key-table.sql`, `bootstrap-analytics.sql`, and `TenancySql.java` interpolate `{{service}}` directly into unquoted PostgreSQL role names (`app_{{service}}`, `migrator_{{service}}`), and `TenancySql.java:297` rejects hyphens (`[a-z][a-z0-9_]{0,40}`). Thus no multi-word service name can satisfy both Kafka topic naming and Postgres tenancy/analytics bootstrap SQL.
- Impact: Rendering the tenancy or analytics kit for any hyphenated service name (including the guide's own primary example `health-record`) produces invalid PostgreSQL SQL (`syntax error at or near "-"`) and fails `TenancySql.provision` with `IllegalArgumentException`.
- Evidence: Direct inspection of `bootstrap.sql:21`, `create-outbox-event-table.sql:31,36`, `create-idempotency-key-table.sql:29,34`, `bootstrap-analytics.sql:35-63`, `TenancySql.java:297`, and `TopicName.java:16`.
- Suggested fix: Use `{{schema}}` (which is already snake_case, e.g., `health_record`) or a dedicated snake_case placeholder (`{{service_sql}}`) for Postgres role names (`app_{{schema}}`, `migrator_{{schema}}`) across the tenancy and analytics SQL/tests, and update `kit/README.md` and `TenancySql.java` accordingly.


### F-43: `CdcSettings` record does not override `toString()`, exposing `cdcPassword` in clear
- Where: `skills/elioo-java-style/kit/common/analytics/src/main/java/{{rootPath}}/core/analytics/CdcSettings.java:19-26`, `skills/elioo-java-style/platform/gateway/services/gateway/src/main/java/com/elioo/gateway/activity/ActivityProperties.java:18-25`, `skills/elioo-java-style/platform/gateway/services/gateway/src/main/java/com/elioo/gateway/auth/keycloak/KeycloakProperties.java:11-13`, `skills/elioo-java-style/platform/gateway/services/gateway/src/main/java/com/elioo/gateway/tenant/TenancyProperties.java:22-34`
- Severity: Minor
- Category: security
- Confidence: verified
- Quote: `public record CdcSettings(boolean enabled, String service, ..., @DefaultValue("") String cdcPassword, ...)` (no `toString()` override)
- Problem: Unlike every other secret-bearing properties record in the kit (`MigrateProperties`, `FlagsProperties.Server`, `TenantDatabase`), `CdcSettings` uses the default record `toString()`, which includes `cdcPassword` in plaintext.
- Impact: If `CdcSettings` is ever logged or included in an exception/diagnostic message, `ANALYTICS_CDC_PASSWORD` leaks in clear (violating D17 / P32).
- Evidence: Compare `CdcSettings.java:19-26` with `MigrateProperties.java:36-40`, `FlagsProperties.java:104-108`, and `TenantDatabase.java:22-25`.
- Suggested fix: Override `toString()` on `CdcSettings` to omit or mask `cdcPassword` (e.g., `cdcPassword=***` when non-blank, `none` when blank).
- Checked by Claude: Confirmed, including the three gateway records.

### F-44: `platform/tenant-registry/config/checkstyle/checkstyle.xml` checks `com.elioo.audit` instead of `com.elioo.tenants`
- Where: `skills/elioo-java-style/platform/tenant-registry/config/checkstyle/checkstyle.xml:8,73`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote: `<property name="format" value="^(?!\s*(\*|//|import )).*\bcom.elioo.audit\.[a-z0-9_.]+\.[A-Z]"/>`
- Problem: The Checkstyle configuration was copied from `platform/audit` without replacing `com.elioo.audit` with `com.elioo.tenants` in the inline fully-qualified project type rule (line 73) and header comment (line 8).
- Impact: Checkstyle silently fails to flag inline fully-qualified `com.elioo.tenants.*` references in `platform/tenant-registry`.
- Evidence: `skills/elioo-java-style/platform/tenant-registry/config/checkstyle/checkstyle.xml:8,73` vs `kit-values.env:3` (`root=com.elioo.tenants`).
- Suggested fix: Replace `com.elioo.audit` with `com.elioo.tenants` on lines 8 and 73 (and escape the dots: `com\.elioo\.tenants`).
- Checked by Claude: Confirmed.

### F-45: `POST /api/tenants/republish` skips `removed` tenants, omitting records the gateway and services rely on after a topic rebuild
- Where: `skills/elioo-java-style/platform/tenant-registry/src/main/java/com/elioo/tenants/tenant/TenantStore.java:126-131`, `skills/elioo-java-style/platform/tenant-registry/src/main/java/com/elioo/tenants/tenant/TenantChange.java:322-328` (vs `platform/tenant-registry/README.md:36,124`, `platform/gateway/.../auth/keycloak/RealmTokenCheck.java:23-26`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: `SELECT ... FROM registry.tenant WHERE status <> 'removed' ...` (`TenantStore.java:127`) vs `A removed tenant's record stays on the topic as proof; it is never tombstoned.` (`README.md:36`) and `publish every tenant again` (`README.md:124`)
- Problem: `TenantChange.republish()` calls `TenantStore.listLive()`, which excludes `status = 'removed'`. If `platform.tenant.v1` is rebuilt or re-seeded via `POST /api/tenants/republish`, removed tenants' records are not republished.
- Impact: After a topic rebuild via `republish`, the gateway loses `removedOrganization` entries (causing tokens of deleted organizations to hit Keycloak introspection, get HTTP 400, and be treated as `Unavailable` / 503 instead of 401), and consumers lose `REMOVED` status records needed to distinguish removed tenants from unknown ones.
- Evidence: `TenantStore.java:126-131`, `TenantChange.java:322-328`, `platform/gateway/.../RealmTokenCheck.java:23-26`, `platform/tenant-registry/README.md:36,124`.
- Suggested fix: Include `status = 'removed'` in `listLive()` (or add `listPublished()` used by `republish()` that includes `active`, `suspended`, `offboarding`, `removed`, and `database`-done `provisioning` tenants).
- Checked by Claude: Partly. Real only if the compacted platform.tenant.v1 topic itself is lost (removed records are never tombstoned, so they stay on it); the README overstates what republish does.

### F-46: `OffboardingFlowIntegrationTest.laterFailureNeverReplacesASuccess` asserts before the failed Kafka record is guaranteed to be consumed
- Where: `skills/elioo-java-style/platform/tenant-registry/src/integrationTest/java/com/elioo/tenants/lifecycle/OffboardingFlowIntegrationTest.java:778-794`, `skills/elioo-java-style/platform/tenant-registry/src/integrationTest/java/com/elioo/tenants/support/KafkaSupport.java:31,44`
- Severity: Important
- Category: tests
- Confidence: verified
- Quote: `kafka.send(CommandResult.TOPIC, id + ":audit", ...); answer(command, id, "export", APPOINTMENT, CLINIC, "succeeded", null); assertThat(results.ofCommand(command)).filteredOn(row -> row.service().equals(AUDIT)).singleElement().satisfies(row -> assertThat(row.status()).isEqualTo("succeeded"));`
- Problem: `CommandResult.TOPIC` is created with 6 partitions (`KafkaSupport.java:31`). The test sends the later `failed` audit result asynchronously with key `id + ":audit"`, then calls `answer(...)` for `APPOINTMENT` with a *different* key (`id + ":appointment"`), which ~5/6 of the time hashes to a different partition and only awaits the `APPOINTMENT` row in the database. Nothing waits for the `id + ":audit"` record to be sent or consumed by `CommandResultListener` before line 790 asserts that `AUDIT` is still `"succeeded"`.
- Impact: If the Kafka listener or upsert path regressed and allowed a later `failed` result to overwrite `succeeded`, this integration test would still pass whenever `APPOINTMENT`'s partition is consumed before `AUDIT`'s failed record is processed (unlike `ProvisioningFlowIntegrationTest.awaitRead`, which sends a marker on the same partition key to create a barrier).
- Evidence: `OffboardingFlowIntegrationTest.java:785-791` uses key `id + ":audit"` for the failed record and `id + ":appointment"` in `answer(...)` (line 291); `KafkaSupport.java:31` sets `PARTITIONS = 6`.
- Suggested fix: Send a marker record with the same key `id + ":audit"` (e.g., for another command or an invalid record that increments `registry.results.invalid`) and await its effect before asserting `AUDIT` remained `"succeeded"`.
- Checked by Claude: Confirmed.

### F-47: Removed tenant's malformed or racing audit records are still stored in `audit_quarantine`
- Where: `skills/elioo-java-style/platform/audit/src/main/java/com/elioo/audit/adapter/in/messaging/AuditEventListener.java:36-38,94-105`, `skills/elioo-java-style/platform/audit/src/main/java/com/elioo/audit/store/QuarantineStore.java:56-78`, `skills/elioo-java-style/platform/audit/src/main/java/com/elioo/audit/adapter/in/messaging/RecordQuarantine.java:30-37`
- Severity: Important
- Category: security
- Confidence: verified
- Quote: `IncomingAuditEvent event = reader.read(record.value()); if (!record.topic().equals(event.service() + TOPIC_SUFFIX)) { throw new InvalidAuditRecordException(...); } Optional<String> tenant = TenantHeader.of(record); if (tenant.isPresent() && removedTenants.contains(tenant.get())) {` (`AuditEventListener.java:95-100`) vs `A record of a tenant removed whole (RemovedTenants) is dropped, not stored and not quarantined: either would hold the removed tenant's value again.` (`AuditEventListener.java:36-37`)
- Problem: Two gaps allow a removed tenant's raw record bytes (which may hold personal data) to be written to `audit.audit_quarantine` after offboarding: (1) `AuditEventListener.onRecord` parses `record.value()` and checks `event.service()` *before* reading `TenantHeader.of(record)` and checking `removedTenants.contains(...)`, so any malformed or service-mismatched record for a removed tenant throws `InvalidAuditRecordException` and is routed to `RecordQuarantine`; (2) `QuarantineStore.quarantine(...)` inserts into `audit.audit_quarantine` without acquiring `TenantLock.lockAndCheckRemoved(db, tenantId)` in a transaction, so even a record that fails concurrently with `audit.remove_tenant_streams` can be inserted after the removal commits.
- Impact: Raw Kafka key, value, and headers of a removed tenant are retained in `audit.audit_quarantine` for the full audit retention period (up to 7 years), violating the post-removal erasure invariant stated in `AuditEventListener`'s Javadoc and R7.
- Evidence: `AuditEventListener.java:36-37,95-105`; `QuarantineStore.java:56-78` performs a plain `INSERT` with no `TenantLock` or `removed_tenant` check; `RecordQuarantine.java:35-36` passes `tenantOf(record)` directly to `store.quarantine(...)`.
- Suggested fix: In `AuditEventListener.onRecord`, check `TenantHeader.of(record)` and `removedTenants.contains(...)` before `reader.read(record.value())`; and in `QuarantineStore.quarantine`, annotate with `@Transactional` and skip the insert when `tenantId != null && TenantLock.lockAndCheckRemoved(db, tenantId)`.
- Checked by Claude: Confirmed.

### F-48: `platform/flags-server` still uses pre-P43 file appenders (`JsonFile`, `ErrorFile`, `LOG_DIR`) and unconditional coloured stdout text (was A4-1)
- Where: `skills/elioo-java-style/platform/flags-server/src/main/resources/logback-spring.xml:1-60`, `skills/elioo-java-style/platform/flags-server/Dockerfile:29-33`, `skills/elioo-java-style/platform/flags-server/build.gradle:100-101`, `skills/elioo-java-style/platform/flags-server/gradle/integration-test-suite.gradle:29`, `skills/elioo-java-style/platform/flags-server/src/integrationTest/java/com/elioo/flags/integration/AccountsIntegrationTest.java:394` (contradicts `RULES.md:130-131` / P43 and `kit/common/src/main/resources/logback-spring.xml:1-49`)
- Severity: Important
- Category: consistency
- Confidence: verified
- Quote:
  - `logback-spring.xml:7,18,40`: `<property name="LOG_DIR" value="${LOG_DIR:-/var/log/elioo}/${appName}"/>` / `<appender name="JsonFile" class="ch.qos.logback.core.rolling.RollingFileAppender">` / `<appender name="ErrorFile" class="ch.qos.logback.core.rolling.RollingFileAppender">`
  - `logback-spring.xml:21`: `<customFields>{"appName":"${appName}"}</customFields>`
  - `Dockerfile:32-33`: `&& mkdir -p /var/log/elioo && chown 10001:10001 /var/log/elioo`
  - `build.gradle:101`: `systemProperty 'LOG_DIR', "${layout.buildDirectory.get().asFile}/test-logs"`
  - `AccountsIntegrationTest.java:394`: `OutputStreamAppender<ILoggingEvent> jsonFile = (OutputStreamAppender<ILoggingEvent>) root().getAppender("JsonFile");`
- Problem: `platform/flags-server/src/main/resources/application.properties:61-69` adopts P43 telemetry (`service.version`, `deployment.environment`, OTLP traces/metrics), yet `flags-server`'s `logback-spring.xml`, `Dockerfile`, Gradle test configs, and `AccountsIntegrationTest` were never updated from pre-P43 logging. Under P43 (`RULES.md:130-131`, `kit/common/src/main/resources/logback-spring.xml`), logs must go to stdout as JSON with `<springProfile name="local">` for coloured text, with no file appenders, no `LOG_DIR`, no `/var/log/elioo` directory, and OTel resource fields (`service.name`, `service.version`, `deployment.environment`) instead of `appName`.
- Impact: In containerised production deployments, `flags-server` emits ANSI-coloured text instead of structured JSON to stdout (breaking log collectors), writes rolling log files into container ephemeral storage at `/var/log/elioo` unless a volume is mounted, and omits the OTel resource fields (`service.name`, `service.version`, `deployment.environment`) used to correlate logs with traces/metrics.
- Evidence: Direct comparison of `platform/flags-server/src/main/resources/logback-spring.xml:1-60` with `kit/common/src/main/resources/logback-spring.xml:1-49` and `RULES.md:130-131` (see also F-10; note `platform/flags-server/README.md:58`, outside this checklist, also still documents `LOG_DIR`).
- Suggested fix: Update `platform/flags-server/src/main/resources/logback-spring.xml` to match `kit/common/src/main/resources/logback-spring.xml` (stdout `Text` under `<springProfile name="local">` and stdout `Json` under `<springProfile name="!local">` with `consoleUser` in `<includeMdcKeyName>` and OTel resource `customFields`), remove `/var/log/elioo` from `Dockerfile`, remove `LOG_DIR` system properties from `build.gradle` and `gradle/integration-test-suite.gradle` (and `README.md:58`), and update `AccountsIntegrationTest.java:394` to look up the `Json` appender instead of `JsonFile`.
- Checked by Claude: Confirmed. The only platform component still on pre-P43 file appenders; build files set LOG_DIR as a workaround.

### F-49: extends F-7 — stale version comments in `platform/flags-server/build.gradle` ("Testcontainers at 1.x", "Checkstyle 10.x") (was A4-2)
- Where: `skills/elioo-java-style/platform/flags-server/build.gradle:33`, `skills/elioo-java-style/platform/flags-server/build.gradle:85`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote:
  - `build.gradle:33`: `// The Boot BOM manages Testcontainers at 1.x; the catalog's version must win.`
  - `build.gradle:85`: `// Checkstyle 10.x pulls in both guava and the legacy google-collections; prefer guava.`
- Problem: Same stale comments as F-7: Spring Boot 4.1.3's BOM already manages Testcontainers 2.x, and `platform/flags-server/gradle/libs.versions.toml:10-11` pins Checkstyle at `14.4.0` and Testcontainers at `2.0.5`.
- Impact: Minor reader confusion when checking whether the workarounds still apply on Boot 4.1.3 / Checkstyle 14.4.0.
- Evidence: `platform/flags-server/build.gradle:33,85` vs `platform/flags-server/gradle/libs.versions.toml:6,10,11`.
- Suggested fix: Update both comments to match Boot 4.1.3 / Checkstyle 14.4.0 (as in F-7).
- Checked by Claude: Confirmed.

### F-50: extends F-40 — `TenantOverridesIntegrationTest.propertyFeedShowsTheOverride` bypasses `FlagDocument.forService(...)`, masking F-40 (was A4-3)
- Where: `skills/elioo-java-style/platform/flags-server/src/integrationTest/java/com/elioo/flags/integration/TenantOverridesIntegrationTest.java:33-46`
- Severity: Important
- Category: tests
- Confidence: verified
- Quote:
  - `TenantOverridesIntegrationTest.java:33,44-45`: `@DisplayName("the property feed holds tenant.<slug>.<route>, and the kit's FlagDocument reads it")` / `FlagDocument document = FlagDocument.parse("[]", feed.body());` / `assertThat(document.properties()).containsEntry("tenant." + slug + "." + uid, "false");`
- Problem: This integration test claims to verify that the kit's `FlagDocument` reads the tenant override from the flags server's property feed, but it calls `FlagDocument.parse("[]", feed.body())` directly and never calls `FlagDocument.forService("svc-" + tag, ...)`. In production, both `ReactiveFlagRefresher` and `ServletFlagRefresher` pass the parsed `FlagDocument` through `FlagDocument.forService(...)`, which currently strips every `tenant.<slug>.<feature>` property (F-40).
- Impact: Because the test skips `FlagDocument.forService(...)`, it passed while end-to-end per-tenant flag overrides from `flags-server` to client services were completely broken.
- Evidence: `TenantOverridesIntegrationTest.java:33-46` vs F-40 (`FlagDocument.java:125-135`, `ReactiveFlagRefresher.java:181-182`, `ServletFlagRefresher.java:129-130`).
- Suggested fix: In `propertyFeedShowsTheOverride`, fetch both `/ff4j/store/groups/svc-<tag>` and `/ff4j/propertyStore/properties`, parse with `FlagDocument.parse(groupBody, feed.body())`, filter through `FlagDocument.forService("svc-" + tag, document)`, and assert that `"tenant." + slug + "." + uid` survives filtering (alongside fixing F-40 in `FlagDocument.forService`).
- Checked by Claude: Confirmed. The test is named "the kit's FlagDocument reads it" but uses parse(), not forService().

### F-51: Own-DB tenant source connector reuses the main connector's `signal.kafka.groupId` on the shared single-partition signal topic (was A5-1)
- Where: `skills/elioo-java-style/platform/analytics/tests/golden/own-db/analytics-source-appointment-own1.json:24-25,32` (rendered by `skills/elioo-java-style/platform/analytics/render_connector.py:113-114`)
- Severity: Important
- Category: correctness
- Confidence: verified
- Quote:
  - `analytics-source-appointment-own1.json:24-25`: `"signal.kafka.groupId": "cdc-signal-appointment"`, `"signal.kafka.topic": "cdc.signal.appointment"` (identical to `tests/golden/tenancy/analytics-source-appointment.json:24-25`)
  - `analytics-source-appointment-own1.json:11,27`: `"heartbeat.action.query": "UPDATE platform.cdc_heartbeat SET beat_at = now() WHERE id = 'own1'"`, `"slot.name": "analytics_appointment_own1"`
- Problem: When a tenanted service runs both a shared-database source connector (`analytics-source-<service>`) and a tenant own-database source connector (`analytics-source-<service>-<alias>`), `render-connector.sh --database <alias>` isolates `slot.name` and the heartbeat row id, but leaves `signal.kafka.groupId` as `cdc-signal-<service>` on the single-partition topic `cdc.signal.<service>`. In Debezium's `KafkaSignalChannel`, two connectors sharing the same `signal.kafka.groupId` on a 1-partition topic either compete in the same consumer group (only one connector is assigned partition 0 and the other receives no signals) or overwrite each other's committed offsets under that group ID.
- Impact: Incremental snapshot signals (`execute-snapshot` on `cdc.signal.<service>`) are silently missed by either the own-db connector or the shared-db connector whenever both run concurrently.
- Evidence: Direct comparison of `tests/golden/own-db/analytics-source-appointment-own1.json:24-25` and `tests/golden/tenancy/analytics-source-appointment.json:24-25`; `platform/analytics/render_connector.py:91,111,113-114`; `platform/kafka/strimzi/topics/cdc.signal.appointment.yaml:11` (`partitions: 1`); `platform/kafka/strimzi/users/kafka-connect.yaml:43-47` already grants `Read` on group prefix `cdc-signal-`.
- Suggested fix: Suffix `signal.kafka.groupId` with `alias` when `alias != "main"` (e.g. `cdc-signal-<service>-<alias>`, already allowed by `kafka-connect.yaml`'s `cdc-signal-` prefix ACL), and update `tests/golden/own-db/analytics-source-appointment-own1.json`.
- Checked by Claude: Doubtful. Debezium's KafkaSignalChannel assigns partition 0 itself and seeks from its own offsets, so a shared signal.kafka.groupId does not split the topic; both connectors see every signal. At most a naming nit.

### F-52: `pull-allowlist.sh` omits `set -e` (false success on `mkdir`/`cp` failure) and mismatches `python3` vs `python3 -I` for PyYAML check (was A5-2)
- Where: `skills/elioo-java-style/platform/analytics/pull-allowlist.sh:9,23,25,41-44`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote:
  - Line 9: `set -u -o pipefail`
  - Line 23: `command -v python3 >/dev/null 2>&1 && python3 -c 'import yaml' >/dev/null 2>&1 || { echo "needs python3 with PyYAML" >&2; exit 2; }`
  - Line 25: `VERSION=$(python3 -I -c '...' "$SOURCE") || exit 2`
  - Lines 41-44: `mkdir -p "$DEST_DIR"` / `cp "$SOURCE" "$DEST"` / `echo "copied $SOURCE to $DEST (version $VERSION)"`
- Problem:
  1. Without `set -e` or explicit error handling on `mkdir -p` and `cp`, if writing to `$DEST_DIR` fails (e.g., read-only directory or permission error), the script continues, prints `"copied $SOURCE to $DEST"`, and exits 0.
  2. Line 23 checks `import yaml` without `-I`, whereas line 25 runs `python3 -I` (isolated mode, which ignores `PYTHONPATH` and user site-packages). On environments where PyYAML is installed in user site-packages or `PYTHONPATH`, the preflight check passes and line 25 fails with `ModuleNotFoundError`.
- Impact: `pull-allowlist.sh` can falsely report success when the copy fails, or fail with an uncaught import error after passing its PyYAML check.
- Evidence: Direct inspection of `skills/elioo-java-style/platform/analytics/pull-allowlist.sh:9,23,25,41-44`.
- Suggested fix: Enable `set -euo pipefail` (or guard `mkdir -p` and `cp` with `|| exit 1`), and pass `-I` on line 23 (`python3 -I -c 'import yaml'`) so both calls use the same import environment.
- Checked by Claude: Confirmed.

### F-53: `platform/analytics/GO-LIVE.md` gives the wrong JMX domain and key for Debezium snapshot metrics (was A5-3)
- Where: `skills/elioo-java-style/platform/analytics/GO-LIVE.md:144`
- Severity: Minor
- Category: docs
- Confidence: verified
- Quote: "`Debezium's snapshot metrics: kafka.connect:type=connector-metrics,context=snapshot,server=<service>,task=0,connector=<name> (JMX, SnapshotCompleted, SnapshotRunning, SnapshotDurationInSeconds)`"
- Problem: Debezium's PostgreSQL connector registers its snapshot and streaming MBeans under the JMX domain `debezium.postgres`, not `kafka.connect`, and does not include a `connector=<name>` property (`debezium.postgres:type=connector-metrics,context=snapshot,server=<topic.prefix>` / `,task=0`). `platform/kafka/strimzi/connect/connect-metrics.yaml:56` uses the correct `debezium.postgres` domain for streaming metrics.
- Impact: An operator following the *Detect an unplanned snapshot* runbook queries a nonexistent JMX ObjectName and gets no match.
- Evidence: `GO-LIVE.md:144` vs `platform/kafka/strimzi/connect/connect-metrics.yaml:56` (`debezium.postgres<type=connector-metrics, context=streaming, server=(.+), task=(.+)>`) and Debezium PostgreSQL connector monitoring documentation.
- Suggested fix: Update `GO-LIVE.md:144` to `debezium.postgres:type=connector-metrics,context=snapshot,server=<service>,task=0`.
- Checked by Claude: Not checked.

### F-54: `platform/analytics/GO-LIVE.md` checklist omits `elioo_analytics_report_refresh_failures_total` from Prometheus metric verification (was A5-4)
- Where: `skills/elioo-java-style/platform/analytics/GO-LIVE.md:53-56` (vs `skills/elioo-java-style/platform/analytics/k8s/prometheus-rules.yaml:64-65`)
- Severity: Minor
- Category: docs
- Confidence: verified
- Quote: "`Check Prometheus reads kafka_connect_connector_state, kafka_connect_task_state, pg_replication_slots_pg_wal_lsn_diff (postgres_exporter) or cnpg_pg_replication_slots_pg_wal_lsn_diff (CloudNativePG; the alert matches both), kafka_consumergroup_lag and elioo_analytics_raw_lag_seconds; an alert on a metric that does not exist never fires.`"
- Problem: `k8s/prometheus-rules.yaml` defines five alerts, the fifth being `AnalyticsReportRefreshFailing` on `elioo_analytics_report_refresh_failures_total` (line 65), but the go-live checklist only lists the metrics for the first four alerts.
- Impact: Operators verifying Prometheus scrape coverage from `GO-LIVE.md` skip confirming that `elioo_analytics_report_refresh_failures_total` is scraped.
- Evidence: Direct comparison of `GO-LIVE.md:53-56` and `k8s/prometheus-rules.yaml:17-71`.
- Suggested fix: Add `elioo_analytics_report_refresh_failures_total` to the metric list in `GO-LIVE.md:55-56`.
- Checked by Claude: Confirmed.

### F-55: `pipeline.sh` `check_hash` can false-pass on empty outputs, and `render-test.sh` overwrites and hides `render` stderr on failure (was A5-5)
- Where: `skills/elioo-java-style/platform/analytics/tests/pipeline.sh:304-311`, `skills/elioo-java-style/platform/analytics/tests/render-test.sh:13-14,23-27`
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote:
  - `pipeline.sh:306-309`: `stored=$(an_q "SELECT patient_id FROM raw.appointment_appointment WHERE id = '$NEW_ID'")` / `expected=$(expected_hash "$PATIENT_1" "$TENANT_OF_PRIMARY")` / `[ "$stored" = "$expected" ] || { bad $name ...; return; }` / `[ "$stored" != "$PATIENT_1" ] || { bad $name ...; return; }`
  - `render-test.sh:13-14`: `render() { env ... "$RENDER" "$@" >/dev/null 2>"$WORK/err"; }`
- Problem:
  1. `pipeline.sh` does not stop when `check_insert` fails, and `check_hash` does not assert `[ -n "$stored" ]`. If `an_q` returns empty (row missing) and `expected_hash` also returns empty (e.g., missing/corrupt `HMAC_KEY`), both `[ "$stored" = "$expected" ]` and `[ "$stored" != "$PATIENT_1" ]` evaluate true and `check_hash` reports `ok patientIdIsHashed`. (By contrast, `check_tenant_hashes` on line 447 guards with `[ -n "$acme" ] && [ -n "$north" ]`.)
  2. In `render-test.sh`, `set -e` is off and all five `render` calls redirect stderr to the same `$WORK/err` without checking exit status or printing `$WORK/err`, so an error from an earlier render is silently overwritten by later calls.
- Impact: `check_hash` can false-pass when both values are empty; `render-test.sh` obscures the cause when `render-connector.sh` fails.
- Evidence: Direct inspection of `pipeline.sh:304-311,447` and `render-test.sh:13-14,23-27`.
- Suggested fix: Guard `pipeline.sh:308` with `[ -n "$stored" ] && [ "$stored" = "$expected" ]`; in `render-test.sh`, check each `render` call's exit code and print `$WORK/err` on failure.
- Checked by Claude: check_hash part confirmed (two empty values pass); render-test.sh part not checked.

### F-56: `HmacHashTest.aTombstoneAndANullKeyPassThrough` never tests a null key (was A5-6)
- Where: `skills/elioo-java-style/platform/analytics/smt/src/test/java/com/elioo/analytics/smt/HmacHashTest.java:178-187`
- Severity: Nit
- Category: tests
- Confidence: verified
- Quote: `void aTombstoneAndANullKeyPassThrough() { ... SourceRecord tombstone = new SourceRecord(null, null, "svc.public.appointment", null, KEY_SCHEMA, new Struct(KEY_SCHEMA).put("id", VALUE), null, null); ... }`
- Problem: Despite the test name `aTombstoneAndANullKeyPassThrough`, the test only creates a tombstone (`value == null`) with a non-null `Struct` key; no record with a `null` key is tested.
- Impact: The `key == null` pass-through branch in `HmacHash.apply` is not exercised by the test that claims to cover it.
- Evidence: `HmacHashTest.java:178-187`.
- Suggested fix: Also pass a record with `key = null` and a non-null `value` (or split into two tests) and assert that the null key stays null while the value column is hashed.
- Checked by Claude: Confirmed.

### F-57: Reactive `BaseRepositoryIntegrationTest` omits `Save`, `Update`, and `Owned` isolation tests present on servlet (was A6-1)
- Where: `skills/elioo-java-style/kit/reactive/src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java:46-441` (vs `skills/elioo-java-style/kit/servlet/src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java:220-566`)
- Severity: Minor
- Category: stack-parity
- Confidence: verified
- Quote: `Servlet counterpart: the same names, the same expectations.` (`kit/reactive/.../BaseRepositoryIntegrationTest.java:40`)
- Problem: Despite the Javadoc claiming parity with the servlet counterpart, the reactive `BaseRepositoryIntegrationTest` omits the entire `Save` (audit stamping + system fallback), `Update` (partial update, enum/UUID binding, SQL-injection literal binding, rejecting `id`/audit/unmapped keys, soft-delete returning the row, empty update), and `Owned` (`findLiveByIdAndOwner`, `updateOwned` refusing wrong owner, `updateOwned` refusing `ownerId` reassignment, `selectOwnedByCriteria` cross-owner isolation) test suites that servlet covers. There are no reactive unit tests for `GenericRepositoryCustomImpl` or `OwnedRepositoryCustomImpl` either.
- Impact: Regressions in reactive `OwnedRepository` cross-owner isolation or `GenericRepository.update` key validation would go undetected by the reactive kit test suite.
- Evidence: Line-by-line comparison of `kit/reactive/.../BaseRepositoryIntegrationTest.java` (441 lines) vs `kit/servlet/.../BaseRepositoryIntegrationTest.java` (835 lines), and `kit/reactive/src/test/` containing no repository unit tests.
- Suggested fix: Port the `Save`, `FindLiveById`, `Update`, and `Owned` nested test classes from servlet's `BaseRepositoryIntegrationTest` into reactive's `BaseRepositoryIntegrationTest`.
- Checked by Claude: Confirmed. Reactive file has no Save, FindLiveById, Update or Owned suites, though its header promises "the same names, the same expectations" and reactive main has update/findLiveById.

### F-58: extends F-40 — `FeatureGateIntegrationTest.routeFlagOffForOneTenantOnly` bypasses `FlagDocument.forService` / flag refresher on both stacks (was A6-2)
- Where: `skills/elioo-java-style/kit/reactive/src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateIntegrationTest.java:323-325`, `skills/elioo-java-style/kit/servlet/src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateIntegrationTest.java:289-291`
- Severity: Important
- Category: tests
- Confidence: verified
- Quote: `flagEngine.replace(new FlagDocument(Map.of(flagOf(RELEASED), new Feature(flagOf(RELEASED), true)), Map.of("tenant.beta." + flagOf(RELEASED), "false")));`
- Problem: Extends F-40. Both reactive and servlet `FeatureGateIntegrationTest.routeFlagOffForOneTenantOnly()` inject the `tenant.beta.<flag>` override straight into `FlagEngine.replace(...)`, skipping `FlagDocument.forService(...)` and the flag refresher. Consequently, both integration tests pass even though `FlagDocument.forService` drops all `tenant.*` properties in production.
- Impact: Gives false integration-test confidence that per-tenant route flag overrides work end-to-end when they are silently stripped on refresh.
- Evidence: Direct inspection of `FeatureGateIntegrationTest.java` on reactive (lines 323–325) and servlet (lines 289–291), compared against F-40 (`FlagDocument.forService` at `kit/common/.../FlagDocument.java:125-135`).
- Suggested fix: Pass the test's `FlagDocument` through `FlagDocument.forService(serviceName, ...)` (or refresh via `ReactiveFlagRefresher` / `ServletFlagRefresher` from a stubbed flags-server response) in `routeFlagOffForOneTenantOnly()`, once F-40 is fixed.
- Checked by Claude: Duplicate: F-40 already cites FeatureGateIntegrationTest calling flagEngine.replace directly. Fold into F-40 as extra locations.

### F-59: Reactive `DynamicCriteriaBuilderTest` omits mapped-key, transient-key, and value-conversion tests present on servlet (was A6-3)
- Where: `skills/elioo-java-style/kit/reactive/src/test/java/{{rootPath}}/core/base/DynamicCriteriaBuilderTest.java:16-29` (vs `skills/elioo-java-style/kit/servlet/src/test/java/{{rootPath}}/core/base/DynamicCriteriaBuilderTest.java:55-112`)
- Severity: Minor
- Category: stack-parity
- Confidence: verified
- Quote: `DynamicCriteriaBuilder.buildSingleValueCriteria(null, Object.class, ...)` (reactive only tests the allowlist check with a `null` template)
- Problem: Servlet's `DynamicCriteriaBuilderTest` tests unmapped/transient key rejection, type conversion (`Instant`, `List<Integer>`), unconvertible-value `FIELD_INVALID` errors, and empty filter maps against a real `JdbcMappingContext`. Reactive's twin only tests `unlistedKeyIsRefused` with a `null` template and never exercises R2DBC mapping lookup or value conversion.
- Impact: Regressions in reactive `DynamicCriteriaBuilder` mapping validation or type conversion would not be caught by unit tests.
- Evidence: Direct comparison of reactive `DynamicCriteriaBuilderTest.java` (29 lines) vs servlet `DynamicCriteriaBuilderTest.java` (113 lines).
- Suggested fix: Mirror servlet's `Mapped` nested test class in reactive `DynamicCriteriaBuilderTest` using `R2dbcMappingContext` and a mocked `R2dbcEntityTemplate`.
- Checked by Claude: Confirmed. Same 116-line DynamicCriteriaBuilder on both stacks; reactive test has one case (29 lines) vs servlet 113 lines.

### F-60: `tests/flags-server/up.sh` same-origin `Origin` toggle check passes on `000` / login redirect and tests an already-disabled flag (was A7-1)
- Where: `tests/flags-server/up.sh:52,88-95`
- Severity: Important
- Category: tests
- Confidence: verified
- Quote:
  - `tests/flags-server/up.sh:89-92`: `code=$(toggle); [ "$code" -lt 400 ] || die "the console toggle answered $code"; code=$(toggle -H "Origin: $BASE"); [ "$code" -lt 400 ] || die "the same-origin toggle with an Origin header answered $code"`
  - `tests/flags-server/up.sh:52`: `cleanup` (calls `rm -f "$JAR" "$BODY"`, deleting the temp files created by `mktemp` on lines 17–18)
- Problem:
  1. `[ "$code" -lt 400 ]` passes when `curl` returns `000` (transport error) or `302` redirecting to `/login` (rejected/unauthenticated session), unlike `tests/flags-server/demo-up.sh:76-83` (`console_ok`), which requires `2xx` or a `3xx` that does not redirect to `/login`.
  2. Line 91 (`toggle -H "Origin: $BASE"`, meant to prove `OriginCheckFilter` accepts same-origin requests) sends `op=disable` *after* line 89 has already disabled `$RELEASED`. If line 91 fails with `000` or redirects to `/login`, line 92 passes (`< 400`) and line 95 (`enable_of == false`) still passes because line 89 already disabled the flag.
  3. Line 52 calls `cleanup` before starting the stack, deleting `$JAR` and `$BODY` created by `mktemp` on lines 17–18 instead of only tearing down compose (unlike `demo-up.sh:40,96`).
- Impact: The smoke test can report `SMOKE OK` even if same-origin `Origin`-header toggles are broken (redirecting to `/login` or dropping the connection).
- Evidence: Direct inspection of `tests/flags-server/up.sh:17-23,41-44,52,88-95` compared against `tests/flags-server/demo-up.sh:40,74-88,96`.
- Suggested fix: Add a `down()` helper for line 52 (leaving `$JAR`/`$BODY` intact); replace `[ "$code" -lt 400 ]` with a `console_ok`-style check rejecting `000` and `/login` redirects; and have the `Origin: $BASE` call toggle the flag in the opposite direction (e.g. `op=enable` then `op=disable`, verifying `enable_of` after each).
- Checked by Claude: Confirmed. Any code < 400 passes, including 000 and 302; the Origin toggle disables an already-off flag.

### F-61: extends F-41 — `tests/analytics/up.sh --tenancy` has no tenant-offboarding step to verify analytics data erasure (was A7-2)
- Where: `tests/analytics/up.sh:302-369`
- Severity: Important
- Category: tests
- Confidence: verified
- Quote: `tests/analytics/up.sh:302-351` (steps `tenant_rows_are_isolated`, `tenant_b_sees_its_own`, `admin_sees_both_tenants`, `cancel_leaves_the_report`, `heartbeat_is_fresh`; no offboarding/removal step)
- Problem: When run with `TENANCY=1`, `tests/analytics/up.sh` verifies cross-tenant isolation, per-tenant reports, admin cross-tenant visibility, and cancellation, but never offboards a tenant or checks that its rows are deleted from `raw.*` and `report.*`. Combined with `TenantRemovedIntegrationTest` bypassing the Kafka listener container (F-41), nothing in the test or smoke suite exercises `TenantRemovedListener` through the real Kafka container.
- Impact: F-41 (`TenantRecordInterceptor` dead-lettering `platform.tenant.v1` removed-tenant records so analytics never erases offboarded tenants) passed the full `--demo-analytics --tenancy` smoke test undetected.
- Evidence: Direct inspection of `tests/analytics/up.sh:251-377`.
- Suggested fix: Add a final step under `[ "$TENANCY" = 1 ]` that offboards `$TENANT_B` via `registry_offboard`, waits for `registry_status "$TENANT_B"` to reach `removed`, and verifies `raw.appointment_appointment` and the admin report no longer hold rows for `$TENANT_B`.
- Checked by Claude: Confirmed. No offboarding step in tests/analytics/up.sh.

### F-62: `wait_up` in three smoke tests matches `*'"UP"'*` anywhere in `/actuator/health`, passing on a `DOWN` service with one `UP` component (was A7-3)
- Where: `tests/flags-server/up.sh:57,60`, `tests/flags-server/demo-up.sh:63`, `tests/messaging/demo-smoke.sh:82`
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote:
  - `tests/flags-server/up.sh:57`: `case $health in *'"UP"'*) break ;; esac`
  - `tests/flags-server/demo-up.sh:63`: `case $health in *'"UP"'*) echo "$2 health=UP"; return 0 ;; esac`
  - `tests/messaging/demo-smoke.sh:82`: `case $health in *'"UP"'*) echo "$2 health=UP"; return ;; esac`
- Problem: Spring Boot Actuator's `/actuator/health` JSON includes nested component statuses (e.g. `{"status":"DOWN","components":{"diskSpace":{"status":"UP"},"db":{"status":"DOWN"}}}`). Matching `*'"UP"'*` anywhere in the string succeeds even when the top-level `"status"` is `"DOWN"`. (`tests/audit/up.sh:103-104` explicitly guards against this with `jq -e '.status == "UP"'`.)
- Impact: `wait_up` returns early on a `DOWN` service whenever any single health indicator is `UP`, causing spurious downstream failures instead of waiting for readiness or reporting the unhealthy component.
- Evidence: Direct inspection of `tests/flags-server/up.sh:57,60`, `tests/flags-server/demo-up.sh:63`, `tests/messaging/demo-smoke.sh:82`, vs `tests/audit/up.sh:103-104`.
- Suggested fix: Parse the top-level status (e.g. `python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status") == "UP" else 1)' <<<"$health"` or `jq -e '.status == "UP"'`, or check `curl -fsS` since Actuator returns HTTP 503 when `DOWN`).
- Checked by Claude: Confirmed. flags-server sets management.endpoint.health.show-components=always.

### F-63: Inconsistent test-count and skipped-test guards across platform build scripts (was A7-4)
- Where: `scripts/build-flags-server.sh:97-103`, `scripts/build-gateway.sh:160-166`, `scripts/build-audit.sh:118-128`, `scripts/build-tenant-registry.sh:144-154`, `scripts/build-connect-image.sh:66-75`
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote:
  - `scripts/build-flags-server.sh:97-102`: `tests=$(cat build/test-results/test/*.xml build/test-results/integrationTest/*.xml 2>/dev/null ...); [ "$total" -gt 0 ] || fail "no test ran"`
  - `scripts/build-gateway.sh:160-165`: `tests=$(cat services/gateway/build/test-results/test/*.xml services/gateway/build/test-results/integrationTest/*.xml 2>/dev/null ...); [ "$total" -gt 0 ] || fail "no test ran"`
  - `scripts/build-audit.sh:125-128`: `unit=$(count test); integration=$(count integrationTest); [ "${unit:-0}" -gt 0 ] ... [ "${integration:-0}" -gt 0 ]` (no `skipped` check)
  - `scripts/build-tenant-registry.sh:151-154`: same as `build-audit.sh` (no `skipped` check)
  - `scripts/build-connect-image.sh:66-75`: runs `./gradlew test jar` with no test-count or skipped-test check
- Problem:
  1. In `build-flags-server.sh` and `build-gateway.sh` (full `build` mode), combining `test/*.xml` and `integrationTest/*.xml` into a single `total > 0` with `2>/dev/null` means the script still passes if `integrationTest` is accidentally disconnected from `check`/`build` and produces zero XML reports.
  2. In `build-audit.sh` and `build-tenant-registry.sh`, `unit > 0` and `integration > 0` are checked separately, but `skipped="0"` is never checked, so `@Disabled` or assumption-skipped tests silently pass.
  3. In `build-connect-image.sh`, neither test count nor skipped count is checked after `./gradlew test jar`.
- Impact: A build-config regression that skips `integrationTest` (flags-server, gateway), disables tests (audit, tenant-registry), or runs zero SMT tests (connect) can pass the proof harness unnoticed.
- Evidence: Direct inspection of all five scripts at the cited lines.
- Suggested fix: In full `build` mode, check `unit > 0`, `integration > 0`, and `skipped == 0` in `build-flags-server.sh`, `build-gateway.sh`, `build-audit.sh`, and `build-tenant-registry.sh`, and check `unit > 0` and `skipped == 0` in `build-connect-image.sh`.
- Checked by Claude: Not checked.

### F-64: `scripts/measure-keycloak-realms.sh` passes the memory threshold when `docker stats` returns empty output (was A7-5)
- Where: `scripts/measure-keycloak-realms.sh:233-242,345-361`
- Severity: Minor
- Category: correctness
- Confidence: verified
- Quote:
  - `scripts/measure-keycloak-realms.sh:345-346`: `C_MEM=$(container_mib); C_HEAP=$(heap_mib)`
  - `scripts/measure-keycloak-realms.sh:357`: `elif [ "$(awk -v m="$C_MEM" -v lim="$MEM_FAIL_MIB" 'BEGIN { print (m >= lim) }')" = 1 ]; then`
- Problem: `run_steps` does not verify that `C_MEM` (or `C_HEAP`) is a non-empty number after `container_mib` / `heap_mib`. If `docker stats` fails or returns no output, `C_MEM` is empty (`""`), `awk -v m="" -v lim="1946" 'BEGIN { print (m >= lim) }'` prints `0`, and the count is recorded as `pass` and advances `CEILING=$N`.
- Impact: A transient `docker stats` failure during measurement silently records a passing row with blank memory and can overstate the Keycloak realm ceiling.
- Evidence: Direct inspection of lines 233–242 and 345–361; verified `awk -v m="" -v lim="1946" 'BEGIN { print (m >= lim) }'` outputs `0`.
- Suggested fix: Validate `C_MEM` and `C_HEAP` in `run_steps` (`case $C_MEM in ''|*[!0-9]*) REASON="cannot read container memory"; return 1 ;; esac` and similarly for `C_HEAP`).
- Checked by Claude: Confirmed. Empty C_MEM reads as 0 in awk.

### F-65: `scripts/build-gateway.sh` silently falls back to YAML syntax parsing when `kubectl apply --dry-run=client` rejects a manifest (was A7-6)
- Where: `scripts/build-gateway.sh:91-105`
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote: `if command -v kubectl >/dev/null 2>&1 && kubectl apply --dry-run=client --validate=false -f "$f" >>"$LOG" 2>&1; then continue; fi; # No kubectl, or no cluster for it to ask: every document must still parse. if python3 -c 'import yaml' ...`
- Problem: When `kubectl` is installed and `kubectl apply --dry-run=client --validate=false -f "$f"` fails because a manifest has invalid Kubernetes structure (e.g. missing `kind`, missing `metadata.name`, or malformed resource object) while still being valid YAML, the script does not fail — it falls through to `yaml.safe_load_all` and passes.
- Impact: The `kubectl` manifest check can never fail the build on its own; structural Kubernetes manifest errors that are valid YAML pass silently.
- Evidence: Direct inspection of `scripts/build-gateway.sh:91-105`.
- Suggested fix: Only fall back to YAML parsing when `kubectl` is not installed (or when its error is specifically a missing kubeconfig/cluster connection error); otherwise fail on non-zero `kubectl` exit.
- Checked by Claude: Confirmed.

### F-66: extends F-32 — `scripts/build-sample.sh` comment cites `GUIDE §10` instead of `GUIDE §18` for tenancy templates (was A7-7)
- Where: `scripts/build-sample.sh:625`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote: `# Tenancy templates (templates/README.md "Tenancy", GUIDE §10, P51): the same destinations without tenancy/, the ref`
- Problem: Same wrong section pointer as F-32 (`templates/README.md:176`): tenancy is `GUIDE §18`, while `§10` is Liquibase.
- Impact: Minor wrong section pointer in script comment.
- Evidence: `scripts/build-sample.sh:625` vs `skills/elioo-java-style/guide/18-tenancy.md`.
- Suggested fix: Change `GUIDE §10` to `GUIDE §18`.
- Checked by Claude: Not checked.

### F-67: `kafka_listeners_return_void` in `violations/common/` imports `reactor.core.publisher.Mono`, violating `no_reactor_types_in_application` on the servlet stack (was A8-1)
- Where: `tests/sample/violations/common/kafka_listeners_return_void/files/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/messaging/VitalSignMonoListener.java:5,14`
- Severity: Important
- Category: stack-parity
- Confidence: verified
- Quote: "`import reactor.core.publisher.Mono;`" (line 5); "`public Mono<Void> on(String value) { return Mono.empty(); }`" (lines 14–16)
- Problem: This violation fixture lives under `violations/common/`, so `scripts/build-sample.sh` runs it on both `--stack reactive` and `--stack servlet`. On the servlet stack, `ArchitectureTest.no_reactor_types_in_application` (`skills/elioo-java-style/kit/servlet/src/test/java/{{rootPath}}/ArchitectureTest.java:195-198`) forbids any class outside `{{root}}.core.config..` from depending on `reactor.core.publisher..`. Because `VitalSignMonoListener` is in `adapter.in.messaging`, running it on servlet breaks **two** ArchUnit rules (`kafka_listeners_return_void` and `no_reactor_types_in_application`) and only compiles because Reactor Netty happens to bring `reactor-core` onto the servlet compile classpath.
- Impact: Violates single-rule isolation on the servlet stack, and will fail to compile on servlet if `reactor-core` is ever removed from the servlet HTTP client's transitive dependencies.
- Evidence: Direct inspection of `VitalSignMonoListener.java:5,14`, `scripts/build-sample.sh:140-141`, and `skills/elioo-java-style/kit/servlet/src/test/java/{{rootPath}}/ArchitectureTest.java:195-198`.
- Suggested fix: Either change `VitalSignMonoListener` in `common/` to return a plain JDK type (such as `String` or `CompletableFuture<Void>`), or split the fixture into `violations/reactive/kafka_listeners_return_void` (returning `Mono<Void>`) and `violations/servlet/kafka_listeners_return_void` (returning `String` or `CompletableFuture<Void>`).
- Checked by Claude: Real, lower than stated (Minor). The fixture breaks two rules on servlet, but build-sample.sh matches per testcase: the kafka_listeners_return_void test itself must fail naming the class, so the right rule is still proven.

### F-68: Analytics violation `EXPECT` files use method names instead of `@DisplayName` (bypassing per-testcase matching), and `analytics_rename_needs_version` breaks three rules at once (was A8-2)
- Where: `tests/sample/violations/common/analytics_identifying_without_reason/EXPECT:1`, `tests/sample/violations/common/analytics_rename_needs_version/EXPECT:1`, `tests/sample/violations/common/analytics_rename_needs_version/apply.sh:5-17`
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote:
  - `analytics_identifying_without_reason/EXPECT:1-2`: `identifyingColumnsNeedAReason` / `vital_sign.created_by`
  - `analytics_rename_needs_version/EXPECT:1-2`: `renamedOrDroppedColumnNeedsVersionBump` / `vital_sign.type`
  - `AnalyticsAllowlistTest.java:120-121`: `@DisplayName("an identifying column in clear needs a reason, or a hash") void identifyingColumnsNeedAReason()`
  - `AnalyticsAllowlistTest.java:188-189`: `@DisplayName("a column dropped, renamed or un-hashed at the same version asks for a version bump") void renamedOrDroppedColumnNeedsVersionBump()`
- Problem:
  1. `scripts/build-sample.sh:780-787` first looks for a JUnit XML `<testcase name="<line 1>">` and verifies that *that* testcase failed with the remaining lines; if no `<testcase>` matches, it falls back to loose substring matching in the build log or any `<failure>` block. Because both tests in `AnalyticsAllowlistTest` declare `@DisplayName`, Gradle writes the `@DisplayName` into `<testcase name="...">` (which `route_role_not_configured/EXPECT:1` accounts for). Using the Java method names in `EXPECT` misses the strict `<testcase>` branch and falls back to matching the method name in the stack trace / build log.
  2. `analytics_rename_needs_version/apply.sh` renames `type` to `kind` in both the changelog and `allowlist.yaml` while leaving `version: 1`, which simultaneously breaks three rules (`renamedOrDroppedColumnNeedsVersionBump`, `changelogDroppingAPublishedColumnNeedsTwoReleases`, and `lockIsCurrent` via `serviceAllowlistHolds`).
- Impact: Both analytics fixtures bypass `build-sample.sh`'s strict `<testcase>` matcher and rely on fallback stack-trace matching; `analytics_rename_needs_version` does not isolate a single rule failure.
- Evidence: Direct inspection of `AnalyticsAllowlistTest.java:120-121,188-189`, `scripts/build-sample.sh:780-796`, both `EXPECT` files, and `analytics_rename_needs_version/apply.sh:5-17`.
- Suggested fix: Put the exact `@DisplayName` string on line 1 of both `EXPECT` files so `build-sample.sh` enforces per-`<testcase>` matching. For `analytics_rename_needs_version`, either drop `type` from `allowlist.yaml` alone (so only `renamedOrDroppedColumnNeedsVersionBump` + `lockIsCurrent` fire, not `changelogDroppingAPublishedColumnNeedsTwoReleases`) or add a dedicated fixture for `changelogDroppingAPublishedColumnNeedsTwoReleases`.
- Checked by Claude: Not checked.

### F-69: extends F-29 — `RoundedReadingController` (both stacks) and `RoundedReadingHandler` put a clinical reading `value` in a URL query parameter (was A8-3)
- Where: `tests/sample/fixtures/reactive/controller-only/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/controller/RoundedReadingController.java:29,47`, `tests/sample/fixtures/servlet/controller-only/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/controller/RoundedReadingController.java:28,46`, `tests/sample/fixtures/reactive/functional-only/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/handler/RoundedReadingHandler.java:33`, `tests/sample/fixtures/reactive/services/meds/src/integrationTest/java/com/elioo/sample/integration/vitalsign/RoundedReadingApiIntegrationTest.java:68,85,96,107`, `tests/sample/fixtures/servlet/services/meds/src/integrationTest/java/com/elioo/sample/integration/vitalsign/RoundedReadingApiIntegrationTest.java:67,84,95,106`
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`@GetMapping public Mono<ResponseEntity<ApiResponse<RoundedReadingResponseDto>>> round(@RequestParam(\"value\") BigDecimal value)`" (`RoundedReadingController.java:46-47`); "`request.queryParam(\"value\")`" (`RoundedReadingHandler.java:33`); "`get(URI + \"?value=72.45\")`" (`RoundedReadingApiIntegrationTest.java:68`)
- Problem: Same pattern as F-29 (`guide/15-feature-flags.md:100-102`): the sample feature-flag fixture passes a clinical reading `value` in the URL query string, contradicting §6 (P33: "No health data or personal data in a URL: not in the path, not in the query string. Ids only; values go in the body.").
- Impact: Sample fixture code contradicts P33 and reinforces the bad example in `guide/15-feature-flags.md`.
- Evidence: Direct inspection of the five fixture files above vs `RULES.md:83`.
- Suggested fix: Update the fixture endpoint and its integration test to take a reading id (`@PathVariable UUID readingId`) or use `POST` with a `@Valid @RequestBody`, matching the fix for F-29.
- Checked by Claude: Not checked.

### F-70: extends F-35 — `RoundedReadingHandler.round` omits `.doOnSuccess(...)` logging (was A8-4)
- Where: `tests/sample/fixtures/reactive/functional-only/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/handler/RoundedReadingHandler.java:30-40` (vs `tests/sample/fixtures/reactive/controller-only/services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/in/controller/RoundedReadingController.java:51-52`)
- Severity: Minor
- Category: consistency
- Confidence: verified
- Quote: "`.doOnNext(value -> log.debug(\"GET rounded-readings\")) .flatMap(useCase::round) .flatMap(rounded -> ServerResponse.ok().bodyValue(ApiResponse.ok(rounded, \"Reading rounded successfully\"))) .doOnError(e -> log.debug(\"GET rounded-readings failed: error={}\", ErrorCodes.of(e)));`" (no `doOnSuccess`)
- Problem: Like `{{Feature}}Handler` in F-35, `RoundedReadingHandler.round` logs entry and error but omits `.doOnSuccess(...)`, contradicting §7 (`RULES.md:114-115`: every layer logs entry, success, and failure; reactive chains keep `doOnSuccess`/`doOnError`). Both `RoundedReadingController` copies log the outcome status at DEBUG.
- Impact: Functional-mode sample fixture drifts from §7 and from its controller-mode counterpart.
- Evidence: Direct inspection of `RoundedReadingHandler.java:30-40` vs `RoundedReadingController.java:51-52` and `RULES.md:114-115`.
- Suggested fix: Add `.doOnSuccess(response -> log.debug("GET rounded-readings done: status={}", response.statusCode()))` before `.doOnError(...)`.
- Checked by Claude: Not checked.

### F-71: `tests/sample/README.md` claims one violation fixture per Enforced rule, but 11 foundational `ArchitectureTest` rules and non-blocking Checkstyle/Spotless/JaCoCo rules have none (and `RULES.md:286` misbadges `view_entities_are_copies`) (was A8-5)
- Where: `tests/sample/README.md:33`, `tests/sample/violations/` (vs `skills/elioo-java-style/RULES.md:12,23,44-46,54-56,80,139,144,169,233-234,237,286`)
- Severity: Minor
- Category: tests
- Confidence: verified
- Quote: "`violations/<stack>/<rule>/`, else `violations/common/<rule>/`: one deliberate violation per Enforced rule" (`tests/sample/README.md:33`) vs "`- **Convention** outbox_event and *_view tables are the stated exceptions to §10's table rules (view_entities_are_copies).`" (`RULES.md:286`)
- Problem: Every one of the 43 violation fixtures names a real enforced rule, but `tests/sample/violations/` does not cover all **Enforced** rules in `RULES.md`: the 11 original `ArchitectureTest` layer/suffix rules (`domain_is_free_of_framework_types`, `domain_does_not_depend_on_adapters`, `application_does_not_depend_on_adapters`, `entities_live_in_the_persistence_adapter`, `controllers_live_in_the_inbound_adapter`, `use_cases_are_inbound_ports`, `persistence_ports_are_outbound_ports`, `persistence_adapters_implement_the_outbound_side`, `request_and_response_dtos_are_split`, `only_one_response_envelope`, `only_one_error_catalogue`) and the non-blocking Checkstyle/Spotless/JaCoCo rules (`PackageName`, `System.out`, inline FQN, Spotless, JaCoCo floor) have no violation fixture. Conversely, `view_entities_are_copies` has both an `@ArchTest` and a violation fixture, yet `RULES.md:286` badges that line **Convention** instead of **Enforced**.
- Impact: Readers of `tests/sample/README.md` may assume every Enforced rule is regression-tested by a violation fixture when the 11 base `ArchitectureTest` rules and base Checkstyle/Spotless/JaCoCo gates are not.
- Evidence: Full cross-check of all 43 directories under `tests/sample/violations/` against `ArchitectureTest.java`, `TenancyArchitectureTest.java`, `AnalyticsAllowlistTest.java`, `checkstyle.xml`, and `RULES.md`.
- Suggested fix: Either add violation fixtures for the uncovered `ArchitectureTest` and Checkstyle rules, or qualify `tests/sample/README.md:33` to state which Enforced rules have fixtures; and badge `view_entities_are_copies` as **Enforced** in `guide/16-messaging.md` (then regenerate `RULES.md`).
- Checked by Claude: Not checked.

### F-72: `tests/sample/README.md` omits `--tenancy`/`--tenancy-rls` (`tenancy/apply.sh`, `TENANCY`), `--analytics-service` (`analytics/service.env`), and `--up` (`up.sh`) (was A8-6)
- Where: `tests/sample/README.md:1-38`
- Severity: Nit
- Category: docs
- Confidence: verified
- Quote: `tests/sample/README.md` lists `values.env`, `error-codes.txt`, `--messaging`, `messaging/apply.sh`, `--audit`, `audit/apply.sh`, `--analytics`, `fixtures/<stack>/`, and `violations/<stack>/<rule>/` (lines 7–38), with no mention of `tenancy/`, `analytics/service.env`, `TENANCY`, or `up.sh`.
- Problem: Three active components in `tests/sample/` — `tenancy/apply.sh` (and the `TENANCY` marker file used by 5 violation fixtures), `analytics/service.env` (for `--analytics-service`), and `up.sh` (for `--up`) — are not documented in `tests/sample/README.md`.
- Impact: Minor documentation drift for anyone reading `tests/sample/README.md` to understand the sample harness inputs.
- Evidence: Direct comparison of `tests/sample/README.md:1-38` with the files in `tests/sample/` and `scripts/build-sample.sh:8-84`.
- Suggested fix: Add bullets for `tenancy/apply.sh` (`--tenancy`, `--tenancy-rls`, `TENANCY` marker), `analytics/service.env` (`--analytics-service`), and `up.sh` (`--up`) to `tests/sample/README.md`.
- Checked by Claude: Not checked.

---

## Challenges to settled decisions

No settled decision (accepted or rejected in `decisions.md`) was found to be fundamentally insecure, broken, or contradicted by Java 25 / Spring Boot 4.1.3 / Gradle 9.9.2 documentation. The defects found (F-1 through F-43) are implementation bugs, drift between earlier guide sections and later accepted proposals (P42–P52), or stack-parity gaps rather than flaws in the settled architectural decisions themselves.

One nuance worth flagging under **P51 (Tenancy) / R10 (`X-Subject-Ref`)** (see **F-18**):
- The settled intent in `guide/06-inbound.md:354` is that `X-Subject-Ref` is a caller-supplied opaque identifier whose value is never logged, yet `CallerContextFilter` / `CallerBaggageFilter` / `BaggageHeadersFilter` place `ref:<value>` into `userId` (which is written to every JSON log line via MDC and propagated in W3C `baggage`). Either the rule text should be narrowed to *"never logged on rejection/drop; valid values appear as `userId=ref:<value>` in MDC/baggage"*, or `userId` MDC/baggage should hold the client `sub` (or a hash) instead of the raw `ref:<value>`.

---

## Cross-cutting patterns

1. **Later accepted proposals (P42–P52) not back-propagated into earlier guide sections (`guide/01`–`guide/14`) and `SKILL.md`:**
   - **P43 (stdout-only JSON, no file appenders):** `guide/04-package-layout.md:150` still describes JSON file and error file appenders (F-10).
   - **P44 (`Idempotency-Key` on create):** `guide/11-tests.md` controller test sample (F-26) and `guide/12-build-and-ship.md` `rest.http` create request (F-27) omit `Idempotency-Key`.
   - **P52 (Analytics CDC):** `SKILL.md:198` and `guide/12-build-and-ship.md` omit the `.block(Duration)` exception for `adapter/in/schedule/*Job` (F-4); `guide/12-build-and-ship.md` `docker-compose.yml` omits `wal_level=logical` (F-31).
   - **P51 (Tenancy):** `SKILL.md:18` omits `platform/tenant-registry/` (F-1); `templates/README.md` cites `§10` instead of `§18` (F-32).
   - **D9 (MapStruct) & D10 (`Ids.newId()` in domain factory):** `guide/05-naming-and-dependencies.md:9,77` (F-12, F-13), `guide/09-persistence.md` (F-23), and `BaseDomain.java:6` (F-39) still show pre-D9/D10 patterns (`null` id, `static from(domain)`).
   - **P12 (`basePackages` removal):** `guide/03-shared-modules.md:190,220` still prescribes `elioo.web.exception-handler.base-packages` despite §8 and `check-skill.sh:1053-1055` banning it (F-9, F-21).

2. **Tenancy × sub-feature interaction bugs where unit/integration tests bypass the real runtime wiring:**
   - **Tenancy × Analytics (`TenantRemovedListener`, F-41):** `TenantRemovedIntegrationTest` calls `listener.on(...)` directly in Java without a Kafka listener container, so it never triggered `TenantRecordInterceptor` (which dead-letters `platform.tenant.v1` removed-tenant records carrying `tenant-id`, confirmed in `platform/tenant-registry/.../TenantEvents.java:93`).
   - **Tenancy × Feature flags (`FlagDocument.forService`, F-40):** `FlagEngineTest` populates `ff4j.getPropertiesStore()` directly rather than through `FlagDocument.forService(...)`, so it missed that `FlagDocument.forService` strips all `tenant.<slug>.<feature>` properties served by `platform/flags-server` (`TenantOverrides.java:18-20`).
   - **Tenancy × Behind-the-gateway JWK fetch (`TenantAdmissionConfig`, F-30):** `withIssuerLocation(issuer)` ignores `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` when `elioo.tenancy.issuer-base` is set.
   - **Tenancy × Hyphenated service names (F-42):** All tests and demos use single-word service names (`meds`, `appointment`, `reporting`), masking unquoted `app_{{service}}` / `migrator_{{service}}` SQL identifiers that fail on hyphenated names like `health-record` (whereas `platform/tenant-registry/.../DatabaseProvisioner.java:71` properly double-quotes `app_<service>`).
   - **Tenancy × Audit quarantine (F-47):** `AuditEventListener.onRecord` validates payload/service before checking `removedTenants`, and `QuarantineStore.quarantine` inserts without `TenantLock.lockAndCheckRemoved`, allowing a removed tenant's malformed or racing records to be persisted in `audit.audit_quarantine`.

3. **Logging & PII rule drift in prose/template examples:**
   - `guide/06-inbound.md:76-86` (F-16), `{{Feature}}Service` templates (F-33), and `{{Feature}}Handler` template (F-35) omit `doOnSuccess`/success logging on read paths.
   - `guide/07-logging.md` example output prints clinical `type=BLOOD_PRESSURE` beside `patientId` (F-20); `guide/06-inbound.md` (F-19) and `guide/15-feature-flags.md` (F-29) put clinical data in URL query strings.
   - Secret-bearing `@ConfigurationProperties` records without `toString()` overrides expose secrets in clear: `CdcSettings` (`cdcPassword`), `ActivityProperties` (`kafka` SASL map), `KeycloakProperties` (`clientSecret`), and `TenancyProperties` (`kafka` SASL map) (F-43).

4. **Reactive vs. Servlet stack parity:**
   - `guide/04-package-layout.md` (F-11) and `guide/05-naming-and-dependencies.md` (F-15) still default to reactive-only class/path names in shared sections.
   - `templates/reactive/` lacks `{{Remote}}ClientAdapterTest.java` (F-36) and wraps `AppException` into `DATABASE_ERROR` in `{{Feature}}PersistenceAdapter` reads (F-34).

---

## Coverage

### Checklist of the files the first pass skipped (review-manifest-session2.txt, final)

| Area | [x] read in full | [~] skimmed, with reason | [ ] unread |
|---|---|---|---|
| 1. platform/tenant-registry | 170 | 6 | 0 |
| 2. platform/gateway | 170 | 1 | 0 |
| 3. platform/audit | 174 | 0 | 0 |
| 4. platform/flags-server | 100 | 0 | 0 |
| 5. platform/analytics, kafka, firebase | 55 | 1 | 0 |
| 6. kit/reactive, kit/servlet tests | 157 | 0 | 0 |
| 7. scripts/, tests/* | 26 | 0 | 0 |
| 8. tests/sample, tests/fixtures | 200 | 0 | 0 |
| **Total (1060)** | 1052 | 8 | 0 |

`[~]` lines, each proven identical with cmp or generated:
- skills/elioo-java-style/platform/firebase/roles-tool/gradle/wrapper/gradle-wrapper.jar (generated binary Gradle 9.9.2 wrapper jar, 49154 bytes)
- skills/elioo-java-style/platform/gateway/services/gateway/src/test/resources/tenancy/platform.tenant.v1.schema.json (byte-identical to kit/common/tenancy/src/test/resources/tenancy/platform.tenant.v1.schema.json, verified by check-skill.sh platform_gateway)
- skills/elioo-java-style/platform/tenant-registry/overlay/apply-overlay.sh (identical to skills/elioo-java-style/platform/keycloak/apply-overlay.sh, verified by check-skill.sh)
- skills/elioo-java-style/platform/tenant-registry/overlay/overlay-lib.sh (identical to skills/elioo-java-style/platform/keycloak/overlay-lib.sh, verified by check-skill.sh)
- skills/elioo-java-style/platform/tenant-registry/src/main/resources/tenancy/platform.tenant-command-result.v1.schema.json (identical to kit/common/tenancy/src/test/resources/tenancy/platform.tenant-command-result.v1.schema.json, verified by check-skill.sh)
- skills/elioo-java-style/platform/tenant-registry/src/main/resources/tenancy/platform.tenant-command.v1.schema.json (identical to kit/common/tenancy/src/test/resources/tenancy/platform.tenant-command.v1.schema.json, verified by check-skill.sh)
- skills/elioo-java-style/platform/tenant-registry/src/main/resources/tenancy/platform.tenant-migration.v1.schema.json (identical to kit/common/tenancy/src/test/resources/tenancy/platform.tenant-migration.v1.schema.json, verified by check-skill.sh)
- skills/elioo-java-style/platform/tenant-registry/src/main/resources/tenancy/platform.tenant.v1.schema.json (identical to kit/common/tenancy/src/test/resources/tenancy/platform.tenant.v1.schema.json, verified by check-skill.sh)

The 160 `platform/*/…/core/**` copies are outside the checklist: `scripts/check-skill.sh platform` proves them byte-identical to `kit/`.
Areas 4–8 were reviewed in parallel (folders `area-4/` … `area-8/`); their findings are F-48–F-72 (`renumbering.txt`).

### First pass

### Read in full (line by line)
- **Phase 1 (100%):** `SKILL.md`, `RULES.md`, `guide/00-how-to-use.md` through `guide/19-analytics.md` (all 20 files), `decisions.md`.
- **Phase 2 — `templates/` (100%):** `templates/README.md`, all `templates/common/`, `templates/reactive/`, and `templates/servlet/` files (plain, messaging, audit, tenancy, analytics) side by side.
- **Phase 2 — `kit/`:** `kit/README.md`, all 283 tracked files in `kit/common/` (core, messaging, tenancy, analytics), all `src/main/` and config/Gradle/Docker files in `kit/reactive/` and `kit/servlet/` side by side, plus key architecture and security/tenancy/analytics integration tests (`ArchitectureTest`, `TenancyArchitectureTest`, `TenantIssuerResolverTest`, `SubjectRefIntegrationTest`, `RealmIssuerIntegrationTest`, `PlatformRlsIntegrationTest`, `RlsIsolationIntegrationTest`, `DatabaseRolesIntegrationTest`, `TenantTransactionIntegrationTest`, `TenantMessagingIntegrationTest`, `MigrateAnalyticsIntegrationTest` on both stacks).
- **Phase 3 — `platform/`:**
  - `platform/kafka/`: `README.md`, `GO-LIVE.md`, `compose.yml`, `check-manifests.sh`, `dlt-replay.sh`, `connect/*`, `compose/*`, `strimzi/{kafka,kafka-ui,kustomization}.yaml`, `strimzi/one-node/kustomization.yaml`, `strimzi/connect/*`, `strimzi/users/{analytics,kafka-connect}.yaml`.
  - `platform/keycloak/`: all 9 files in full.
  - `platform/firebase/`: all 7 text/source/test files in full.
  - `platform/gateway/`: `README.md`, `application.properties`, `Dockerfile`, `k8s/{deployment,ingress,configmap}.yaml`, and all security/routing/tenancy/rate-limit/activity/trace core classes (`SecurityChains`, `TokenCheckWebFilter`, `GuardedTokenCheck`, `RealmTokenCheck`, `Rfc7662TokenCheck`, `LocalJwtPreCheck`, `SingleFlightAuthorizedClientManager`, `KeycloakEndpoints`, `SessionTokenSource`, `CsrfCookieWebFilter`, `FirebaseTokenCheck`, `HeaderHygieneFilter`, `ClientIpResolver`, `ForwardedHeadersFilter`, `SecurityHeadersFilter`, `AuthHostAllowlist`, `DirectoryTenantGate`, `TenantHeaderFilter`, `TenantRouteFilter`, `TenantResolver`, `TenantCodePage`, `TenantDirectory`, `TenantFeed`, `TenantClientRegistrations`, `ClientKeys`, `RateLayers`, `RateLayer`, `TenantRateLimitFilter`, `UserRateLimitFilter`, `IpRateLimitFilter`, `ActivityRecorder`, `BaggageHeadersFilter`).
  - `platform/flags-server/`: `README.md`, `application.properties`, `SecurityConfig`, `TenantOverrides`, `TenantOverridesController`, `RegistrationController`, `StaticTokenFilter`, `FlagReadController`, `OriginCheckFilter`, `AccountStateFilter`, `grant-runtime-user.sql`.
  - `platform/audit/`: `README.md`, `application.properties`, `grant-runtime-user.sql`, `create-remove-tenant-function.sql`, `AuditEventListener`, `ActivityListener`, `TenantCommandListener`, `AuditSearchController`, `ConsoleScope`, `CsvExport`, `ConsoleSecurityConfig`, `KeycloakRegistrations`.
  - `platform/tenant-registry/`: `README.md`, `SecurityConfig`, `TenantEvents`, `TenantCommands`, `DatabaseProvisioner`, `OverlayEnv`, `DropDatabaseStep`, `docker/context-db-bootstrap.sql`.
  - `platform/analytics/`: `README.md`, `render-connector.sh`, `render_connector.py`, all 4 SMT classes (`HmacHash`, `KeepStoredValues`, `TenantId`, `SchemaCopy`), `compose/init-analytics.sql`.
- **Phase 4 — Proof:** `scripts/check-skill.sh`, `scripts/rules-index.py`, `scripts/build-sample.sh` (header/flags/routing), `tests/tenancy/up.sh` (lines 1–250), `tests/analytics/up.sh` (lines 1–250), `tests/gateway/up.sh` (lines 1–250).
- **Command run:** `bash scripts/check-skill.sh all` — exited 0 (`names`, `decisions`, `guide`, `templates`, `kit`, `skill`, `hygiene`, `platform_error_codes`, `platform_flags_server`, `platform_gateway`, `platform_analytics`, `platform_tenant_registry`, `platform` all `ok`; note `shellcheck`, `PyYAML`, and `promtool` were not installed on this host, so those 4 sub-checks printed `note`/`skipped`).

### Skimmed or skipped (and why)
- **Strictly skipped (per Hard Rule 2):** Everything under `tests/behaviour/` — never opened, listed, or grepped.
- **Skipped repetitive/copied files:**
  - ~70 secondary unit/integration test files in `kit/{reactive,servlet}/` (after reading all `src/main/` and all key security/tenancy/analytics integration tests on both stacks).
  - Boilerplate `core/` copies in `platform/{gateway,flags-server,audit,tenant-registry}` (verified byte-identical to `kit/` by `check-skill.sh platform`).
  - Boilerplate individual Strimzi topic/user YAML files in `platform/kafka/strimzi/` and Thymeleaf HTML templates / secondary DTOs / unit tests in `platform/{gateway,flags-server,audit,tenant-registry}`.
  - `demo/` and `demo-servlet/` (context/demo apps, not part of `skills/elioo-java-style/`).
