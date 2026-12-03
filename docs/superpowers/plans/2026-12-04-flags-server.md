# The flags server (P47) implementation plan

> **Controller ruling (2026-12-04, before execution):** the server's copy of `ErrorCode` keeps
> `DATABASE_ERROR` at **500**, exactly as the kit has it (P38, accepted 2026-12-04, answers 500
> `DATABASE_ERROR`); only additions such as `REQUEST_TOO_LARGE` are allowed in the copy. Where a
> task says 503 for `DATABASE_ERROR`, apply this ruling instead.


> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The central ff4j server that the merged feature-flags client (P41) already reads. Developers and
the support team sign in, see every API of every service grouped by service, switch one off,
release one or change a switch, and every change and sign-in is in an audit trail nobody can edit.
Services register their routes and switches with it on start and then every 24 h.

**Architecture:**
- **The server** is `skills/elioo-java-style/platform/flags-server/`, a complete single-module
  servlet service built from the servlet kit.
  - ff4j-core 3.0.0 runs on ff4j's Spring-JDBC stores over Postgres. The stores are wrapped by our
    audit decorators, and ff4j-web's console is mounted as a servlet with its navigation fragment
    overridden.
  - It has three small Spring MVC endpoints of its own: two reads in the client's contract, and
    the registration endpoint. It never mounts `ff4j-webapi`.
  - It has three security chains (read token, register token, form login over local accounts), a
    stale page and an audit page.
- **The client change** is confined to the kit's `core/flags` on both stacks. The refresher's own
  thread sends one registration, built from the gate's mapped routes and the chosen switches,
  after the context starts and every `elioo.flags.registration-interval` from then on.
- **The proof:**
  - the server's own tests, including a contract test that feeds the server's answers into the
    kit's `FlagDocument.parse`;
  - `scripts/build-flags-server.sh` (`--up` runs a compose smoke test);
  - both demos running against the server with `FLAGS_ENABLED=true`.

**Tech Stack:** Java 25, Spring Boot 4.1.3 (Spring MVC on virtual threads, Spring Security,
Thymeleaf, Spring JDBC, HikariCP, Liquibase), Gradle 9.9.2, ff4j 3.0.0 (`ff4j-core`, `ff4j-web`,
`ff4j-store-springjdbc`), OpenFeature 1.23.0 (client only), Postgres 17, Testcontainers, WireMock.

**Spec:** `docs/superpowers/specs/2026-12-03-ff4j-server-design.md`, approved 2026-12-03. Read all
of it first. Section numbers below (`§5.3`) refer to it; `guide §N` means
`skills/elioo-java-style/guide/NN-*.md`. The merged client is described in
`guide/15-feature-flags.md` and built by `docs/superpowers/plans/2026-12-02-feature-flags-client.md`.

Path shorthands used below:
- `S` = `skills/elioo-java-style`
- `P` = `S/platform/flags-server`
- `J` = `P/src/main/java/com/elioo/flags`
- `IT` = `P/src/integrationTest/java/com/elioo/flags/integration`
- `K<x>` = `S/kit/<x>/src/main/java/{{rootPath}}/core/flags` (`Kcommon`, `Kservlet`, `Kreactive`;
  their tests are under the same path with `src/test`)

## Global Constraints

**Scope (parallel work)**
- This plan runs in parallel with plans on another branch that change the kit's security roles,
  idempotency, cache and telemetry. So kit changes here are limited to:
  - `core/flags/**` (main and test) on `common/`, `reactive/` and `servlet/`;
  - the `elioo.flags.*` block of both stacks' `application.properties`;
  - the `core/flags` row of `S/kit/README.md`;
  - the `core/flags` entries of the `KIT_*_FILES` lists in `scripts/check-skill.sh`.
- No other kit file changes: not security, `ErrorCode`, the build files, the catalog, compose or
  the Dockerfile. Whatever else the server needs is a copy inside `P`.
- Never open anything under `tests/behaviour/`.
- No employer, company, client or office product name in any file (`check-skill.sh names`).
- Work on branch `feat/flags-server`, from `docs/platform-designs`; no push. Every commit ends
  with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

**Versions**
- Java 25, Spring Boot 4.1.3 and Gradle 9.9.2, as in the kit.
- `org.ff4j:ff4j-core`, `org.ff4j:ff4j-web` and `org.ff4j:ff4j-store-springjdbc` at 3.0.0, and
  nothing else from ff4j.
- **Never** `ff4j-webapi`, Jersey or Swagger 1 on the server's classpath (§4).

**Client contract, unchanged (§5.2)**
- `GET /ff4j/store/groups/{group}` answers 200 with a JSON array in `FeatureApiBean` shape
  (`uid`, `enable`, `description`, `group`, `permissions`, `flippingStrategy` {`type`,
  `initParams`}, `customProperties`). A group with no features, or an unknown group, answers 404.
- `GET /ff4j/propertyStore/properties` answers 200 with a JSON array in `PropertyApiBean` shape
  (`name`, `description`, `type`, `value` as a string, `fixedValues`).
- Any other path under `/ff4j/**` is 404, and no write method exists there. Errors use the kit's
  envelope.

**Client registration (§5.4)**
- `elioo.flags.server.register-token` (`FLAGS_SERVER_REGISTER_TOKEN`, none). When it is absent,
  nothing is registered and one INFO line says so.
- `elioo.flags.registration-interval` (`FLAGS_REGISTRATION_INTERVAL`, `24h`).
- The registration is sent after the context starts, then every interval, from the refresher's
  own thread, after that refresh's fetch.
- On failure (server down, non-2xx, timeout): one WARN with the status only, and it tries again on
  the next refresh until it succeeds. It never blocks startup, a request or the fetch.
- It is sent only when `elioo.flags.enabled=true` (no refresher, no registration).

**Registration rules (§5.3), one transaction per request**
- Body at most 256 KB (`262144` bytes).
- A missing route flag is created in group `<service>`: `released` gives `enable=true`,
  unreleased gives `enable=false`.
- A missing switch is created as a `PropertyString`: value `default`, `fixedValues` = `variants`.
- An existing flag or switch is never changed, except for:
  - new variants added to `fixedValues`;
  - the release rule (§5.3 3).
- Every registered uid gets `last_registered_at = now`.
- Everything created or released is audited with actor `registration:<service>`, type
  `REGISTRATION`.
- The answer is 200 `{"created":n,"released":n,"unchanged":n}`.
- Bad input answers 400 in the envelope, and nothing is written: an invalid service, a flag not
  starting with `route.`, or a switch not starting with `<service>.`.

**Server shape**
- Package `com.elioo.flags`, `spring.application.name=flags-server`, database schema `flags`.
- Its parts are `config/`, `console/`, `api/`, `audit/`, `account/` and `store/`, plus `core/`
  copied from the kit. There are no slices, and the kit's `core/flags` is not copied.
- Server properties use the prefix `elioo.flags-server.*`. The environment variables are §5.8's:
  - `FLAGS_DB_URL`, `FLAGS_DB_USER`, `FLAGS_DB_PASSWORD`;
  - `FLAGS_DB_MIGRATION_USER`, `FLAGS_DB_MIGRATION_PASSWORD`;
  - `FLAGS_READ_TOKENS`, `FLAGS_REGISTER_TOKENS`;
  - `FLAGS_BOOTSTRAP_ADMIN_USERNAME`, `FLAGS_BOOTSTRAP_ADMIN_PASSWORD`;
  - `FLAGS_COOKIE_SECURE` (default `true`), `FLAGS_STALE_AFTER` (`30d`), `FLAGS_SESSION_IDLE`
    (`30m`).
- One replica; sessions in memory.
- `server.forward-headers-strategy=framework`.
- Only `/actuator/health` is exposed, and it includes the database.
- No cache: every read goes to the store.

**Security (§6)**
- Chain 1 (`/ff4j/**`): `Authorization: Bearer <read token>`. Only `GET /ff4j/store/groups/*`
  and `GET /ff4j/propertyStore/properties` are allowed.
- Chain 2 (`/flags/registrations`): `Bearer <register token>`. Only `POST` is allowed.
- Chain 3 (everything else): form login with a session; an anonymous request is redirected to
  `/login`.
- Chains 1 and 2: no token or a wrong one answers 401 `AUTH_REQUIRED`. Anything not allowed, with
  a valid token, answers 404, the no-route answer. Both chains are stateless, with CSRF off.
- Tokens: one or two per list, compared in constant time, and never logged.
- Accounts:
  - no sign-up; one named account per person; one role with full rights;
  - passwords are bcrypt at cost 12, at least 12 characters, and not equal to the username;
  - 5 failed sign-ins lock the account for 15 minutes;
  - an account is disabled, never deleted;
  - the session idle timeout is 30 minutes;
  - a temporary password (the bootstrap admin's, a new account's, a reset one) must be changed at
    the first sign-in.
- The session cookie is `HttpOnly`, `Secure` (from `FLAGS_COOKIE_SECURE`) and `SameSite=Strict`.
  Security headers: frame denial, `nosniff`, and a strict CSP that allows only this server.
- `/ff4j-console/**` has CSRF off. An origin check answers 403 when the request carries `op=` or
  a non-GET method and its `Origin` (or else its `Referer`) is present and not this server. Our
  own pages keep Spring's CSRF tokens.

**Store and audit (§5.6, §5.7)**
- Liquibase owns the schema. The four ff4j tables are copied from ff4j-core 3.0.0's
  `schema-ddl.sql` (column names and sizes as there, unquoted, under schema `flags`).
- `FF4J_AUDIT` is never created. `createSchema()` and `clear()` are refused, and ff4j's own event
  audit is off.
- Two database users:
  - Liquibase runs as the owner (`FLAGS_DB_MIGRATION_USER`);
  - the application runs as the runtime user (`FLAGS_DB_USER`), with read and write on the ff4j,
    account and registration tables and only `INSERT, SELECT` on `audit_event`.
- `audit_event` has the columns `id`, `at`, `actor`, `actor_type` (`USER|REGISTRATION|SYSTEM`),
  `action`, `target_type` (`FEATURE|PROPERTY|GROUP|ACCOUNT|SIGN_IN`), `target`, `before`
  (jsonb), `after` (jsonb) and `trace_id`.
  - One row is written in the same transaction as each change.
  - No code path updates or deletes a row, and rows are kept until a person archives them.

**Logging (§5.8, guide §7)**
- A console user's name goes to the MDC key `consoleUser` and to audit `actor`. `userId` stays
  unused here.
- Never a token, a password or a password hash in a log line, an audit row or an exception
  message.

**Verification (every task names which it runs)**
- `bash scripts/check-skill.sh all`: every part prints `ok`.
- `bash scripts/build-sample.sh --stack reactive|servlet`, with the modes `--kit-only`,
  `--functional` (reactive only), `--up` and `--violation <rule>`. Each mode prints its `ok` line.
  Report the test counts, and lose none against the counts before the task.
- `bash scripts/build-flags-server.sh`, created in Task 1, and its modes `--up` and
  `--demo <dir>`.
- `./gradlew build` in `demo/` and in `demo-servlet/`.

## Review Focus

1. **Two instances of one service register at the same moment** (a rolling deploy). Both should
   answer 200, with each flag created once and one CREATE audit row per flag, never a 500 from a
   primary-key race (Task 7).
2. **A route flag or switch name longer than ff4j's 100-character uid column, or variants beyond
   `FIXEDVALUES`' 1000 characters.** This should be 400 naming the field, with nothing written;
   never a 500 from the database (Task 7).
3. **A password longer than 72 bytes** (bcrypt's limit; 30 three-byte characters are 90 bytes).
   It should be refused with the rule's message when set or changed; never a 500, never silently
   truncated (Task 6).
4. **The last enabled account, or a user disabling their own account.** This should be refused,
   so the console can never be left with nobody able to sign in (Task 6).
5. **A registration body over 256 KB sent chunked, with no `Content-Length`.** This should be
   413, after reading at most 256 KB + 1 bytes; never read whole into memory (Task 7).

---

## File structure

```
P/                                   a single-module Gradle service (no wrapper jar, like the kit)
  settings.gradle  build.gradle  gradle/{libs.versions.toml,integration-test-suite.gradle,spotless.gradle,wrapper/gradle-wrapper.properties}
  config/checkstyle/checkstyle.xml   Dockerfile  docker-compose.yml  docker/init-db.sql  README.md
  src/main/java/com/elioo/flags/
    FlagsServerApplication.java
    core/**                          copied from the kit (Task 1 lists the files), rendered root com.elioo.flags
    config/   FlagsServerProperties, Ff4jConfig, SecurityConfig
    store/    AuditedFeatureStore, AuditedPropertyStore, FeatureState, PropertyState, RegisteredFlags
    audit/    Actor, ActorType, TargetType, AuditTrail, AuditEvent, AuditQuery, AuditController
    api/      FlagReadController, FeatureJson, PropertyJson, StaticTokenFilter, BodyLimitFilter,
              RegistrationController, RegistrationRequest, RegistrationResult, Registrar
    console/  ConsoleServletConfig, OriginCheckFilter, StaleController, StaleFlags
    account/  ConsoleUser, ConsoleUsers, ConsoleUserDetailsService, BootstrapAdmin, PasswordPolicy,
              AccountService, AccountStateFilter, SignInEvents, ConsoleUserMdcFilter,
              LoginController, PasswordController, AdminUsersController
  src/main/resources/ application.properties, application-local.properties, logback-spring.xml,
              db/changelog/*, views/view-navbar.html, templates/{layout,login,password,users,stale,audit}.html
  src/test/java/com/elioo/flags/ ...unit tests
  src/integrationTest/java/com/elioo/flags/integration/ ...integration tests (+ kit/core/flags/FlagDocument.java copy)
scripts/build-flags-server.sh        build, --up, --demo <dir>
tests/flags-server/up.sh             the server's compose smoke test
tests/flags-server/demo-up.sh        a demo's smoke test against the server
```

---

### Task 1: The server's skeleton, with ff4j's stores and console proved on Boot 4

This is the spec's first plan task (§5.6, §7). It proves that the Spring-JDBC stores work on
Spring 7 and Postgres, and that every console tab works or is hidden, with ff4j's event audit off
and no Jersey on the classpath. Security comes in Task 2, so the console is open in this task's
tests.

**Files:**
- Modify `S/decisions.md`:
  - add `## P47 The flags server (ff4j), with registration` in the existing entry format:
    - `Status: accepted`, `Decided: 2026-12-03`, `Proposed: 2026-12-03`;
    - `Evidence:` the spec path; `Today:` (services have no server to read);
    - `Change:` (§2 goals in one paragraph); `Cost:`; `Lean: accept`;
    - `Guide section: 15`; `Spec:` the spec path;
  - set `## Next id: P48`.
- Create the build files:
  - `P/settings.gradle`: `rootProject.name = 'flags-server'`.
  - `P/build.gradle`: the kit's root `build.gradle` body at top level (the single-module form its
    header describes), plus the servlet `service.build.gradle` pieces this service uses:
    - kept: webmvc, validation, actuator, data-jdbc, liquibase, zipkin, logstash encoder,
      java-uuid-generator, postgresql;
    - added: `spring-boot-starter-thymeleaf`, `libs.ff4j.core`, `libs.ff4j.web` and
      `libs.ff4j.store.springjdbc`;
    - kept as in the kit: the `integrationTest` suite, Checkstyle, JaCoCo (floors 0.70 line and
      0.50 branch), and `bootJar { archiveFileName = 'flags-server.jar' }`;
    - none of: oauth2 resource server, restclient, reactor-netty, mapstruct, springdoc,
      resilience4j or openfeature.
  - `P/gradle/libs.versions.toml`: the kit's catalog plus the libraries `ff4j-web` and
    `ff4j-store-springjdbc` (`version.ref = "ff4j"`).
  - `P/gradle/integration-test-suite.gradle`, `P/gradle/spotless.gradle`,
    `P/gradle/wrapper/gradle-wrapper.properties`: copies of the kit's servlet suite and common
    files.
  - `P/config/checkstyle/checkstyle.xml`: the kit's servlet one, rendered with root
    `com.elioo.flags`.
- Create the copied core (`{{root}}` rendered as `com.elioo.flags`). From `kit/common`:
  - `core/config/ClockConfig`, `core/config/LoggingConfig`;
  - `core/filters/{HeaderNames,MDCKeys,RequestLogProperties,TraceIds}`;
  - `core/response/{ApiMeta,ApiResponse,PaginationMeta,ProblemDetail}`;
  - `core/util/{Ids,PiiMasker}`;
  - `core/util/exception/{AppException,ErrorCodes}`;
  - `core/validation/ErrorCode`, with `DATABASE_ERROR(503, "Database unavailable")` for §8.

  From `kit/servlet`:
  - `core/adapter/in/web/{GlobalExceptionHandler,LastResortErrorHandler}`;
  - `core/filters/IWebFilter`;
  - `core/security/SecurityErrorWriter`.
- Create the application:
  - `J/FlagsServerApplication.java`;
  - `J/config/FlagsServerProperties.java`;
  - `J/config/Ff4jConfig.java`;
  - `J/console/ConsoleServletConfig.java`.
- Create the resources:
  - `P/src/main/resources/application.properties`, with the Global Constraints' properties,
    `spring.datasource.hikari.schema=flags`, an explicit Hikari pool (`maximum-pool-size=10`,
    `connection-timeout=3000`, each with its reason),
    `spring.liquibase.parameters.runtimeUser=${FLAGS_DB_USER}` and
    `management.endpoints.web.exposure.include=health`;
  - `logback-spring.xml`: the kit's, plus `<includeMdcKeyName>consoleUser</includeMdcKeyName>`.
- Create the schema in `P/src/main/resources/db/changelog/`:
  - `db.changelog-master.yaml`;
  - `create-schema.sql`: schema `flags`, then `GRANT USAGE ON SCHEMA flags TO ${runtimeUser}`;
  - one changeset per ff4j table: `create-ff4j-features-table.sql`,
    `create-ff4j-roles-table.sql`, `create-ff4j-custom-properties-table.sql`,
    `create-ff4j-properties-table.sql`;
  - `create-console-user-table.sql`, `create-audit-event-table.sql`,
    `create-flag-registration-table.sql`, each with `COMMENT ON`, `CHECK`s and `--rollback` (guide
    §10);
  - `grant-runtime-user.sql`: the runtime user's grants from Global Constraints.
- Create `P/docker/init-db.sql`. It creates the local runtime role `flags_app` (password
  `flags_app`, local only) with `CONNECT`; the owner is the container's own user.
- Create `P/src/main/resources/views/view-navbar.html`: a copy of ff4j-web 3.0.0's
  `views/view-navbar.html`, with these changes:
  - the PayPal form, external images and language menu are removed;
  - every tab that fails Step 4 is removed;
  - links to `/flags/stale`, `/audit`, `/admin/users` and `/account/password` are added.
- Create the tests:
  - `IT/AbstractFlagsServerTest.java`;
  - `IT/SchemaIntegrationTest.java`;
  - `IT/ConsoleTabsIntegrationTest.java`;
  - `P/src/test/java/com/elioo/flags/ClasspathTest.java`;
  - `P/src/test/java/com/elioo/flags/config/FlagsServerPropertiesTest.java`.
- Create `scripts/build-flags-server.sh` (build mode only in this task).
- Modify `scripts/check-skill.sh`:
  - add a `platform` part (listed in `all` and in the usage line);
  - add `$S/platform` to `check_hygiene`'s directories.

**Interfaces (Produces):**

```java
@ConfigurationProperties("elioo.flags-server") @Validated
public record FlagsServerProperties(List<String> readTokens, List<String> registerTokens,
        BootstrapAdmin bootstrapAdmin, @NotNull Duration staleAfter) {
    // compact ctor: each list 1..2 entries, none blank, each >= 32 chars, no token in both lists;
    // toString shows "***" for every token
    public record BootstrapAdmin(String username, String password) {}   // toString masks password
}
// Ff4jConfig
@Bean FeatureStoreSpringJdbc ff4jFeatureStoreJdbc(DataSource dataSource);
@Bean PropertyStoreSpringJdbc ff4jPropertyStoreJdbc(DataSource dataSource);
@Bean FeatureStore featureStore(FeatureStoreSpringJdbc jdbc);      // Task 3 returns the decorator
@Bean PropertyStore propertyStore(PropertyStoreSpringJdbc jdbc);   // Task 3 returns the decorator
@Bean FF4j ff4j(FeatureStore featureStore, PropertyStore propertyStore); // setEnableAudit(false), autocreate off
// ConsoleServletConfig: ServletRegistrationBean<FF4jDispatcherServlet> at "/ff4j-console/*", setFf4j(ff4j) before init
public static final String CONSOLE_PATH = "/ff4j-console";
```

`AbstractFlagsServerTest` is `@SpringBootTest(RANDOM_PORT)` with profiles `test` and
`integration`. It runs one `postgres:17-alpine` container: database `flags`, user `flags_owner`,
and `P/docker/init-db.sql` copied to `/docker-entrypoint-initdb.d/`. It wires these properties:

| Property | Value |
|---|---|
| `spring.datasource.*` | `flags_app` |
| `spring.liquibase.user` and `password` | `flags_owner` |
| read tokens | `READ_TOKEN` and `READ_TOKEN_2` |
| register tokens | `REGISTER_TOKEN` |
| bootstrap admin | `admin` / `first-password-123` |

The three tokens are 40-character constants. The class exposes:
- `baseUrl()`;
- `ownerJdbc()`, a `JdbcClient` as the owner, for cleanup and for reading rows the runtime user
  may not change;
- `appJdbc()`, the application's `JdbcClient`.

- [ ] **Step 1: Write the failing tests**
  - `FlagsServerPropertiesTest`:
    - `oneOrTwoTokensPerList`;
    - `threeTokensRefused`;
    - `blankOrShortTokenRefused` (31 characters);
    - `sameTokenInBothListsRefused`;
    - `toStringNeverShowsATokenOrThePassword`;
    - `staleAfterIsRequired`.
  - `ClasspathTest.noWebapiJerseyOrSwagger1`: `Class.forName` throws `ClassNotFoundException` for
    `org.ff4j.web.api.resources.FF4jResource`, `org.glassfish.jersey.server.ResourceConfig` and
    `io.swagger.annotations.Api`.
  - `SchemaIntegrationTest`:
    - `liquibaseCreatesTheFf4jAndServerTables`: `information_schema.tables` in `flags` holds
      exactly `ff4j_features`, `ff4j_roles`, `ff4j_custom_properties`, `ff4j_properties`,
      `console_user`, `audit_event` and `flag_registration` (plus Liquibase's two), and no
      `ff4j_audit`.
    - `springJdbcStoresRoundTrip`: create a feature with group `meds`, permissions `[DOCTOR]` and
      a `WhiteListStrategy` (`whiteList=u1`) through the `FeatureStore` bean, then read it back
      equal. Do the same for a `PropertyString` `meds.x` = `a` with fixed values `[a, b]`.
    - `runtimeUserCannotUpdateOrDeleteAuditRows`: through `appJdbc()`, an `INSERT` and a `SELECT`
      on `flags.audit_event` succeed; `UPDATE` and `DELETE` fail with SQLState `42501`.
    - `runtimeUserCannotChangeTheSchema`: `CREATE TABLE flags.x (id int)` as the runtime user
      fails with `42501`.
    - `ff4jEventAuditIsOff`: `ff4j.isEnableAudit()` is false.
  - `ConsoleTabsIntegrationTest`:
    - `everyLinkedConsolePageAnswers`: GET `/ff4j-console/`, collect every `href` of the
      sub-navigation on the home and features pages, then GET each one. Each answers 200, its
      body has no `Exception`, and no ERROR line is logged.
    - `consoleAssetsAreServedLocally`: every `static/…` CSS, JS and image the console pages
      reference answers 200, and no page references `http://` or `https://` outside this server.
    - `navigationLinksOurPages`: the navigation has the four `href`s above.
- [ ] **Step 2: Write `scripts/build-flags-server.sh` and run it.**
  - Usage: `bash scripts/build-flags-server.sh [--up | --demo <dir>]`; only the build mode in this
    task.
  - It copies `P` to `build/flags-server/` (fresh), reuses `build/.wrapper-cache` as
    `build-sample.sh` does, and runs `./gradlew build --console=plain`.
  - It logs to `build/flags-server-logs/<mode>.log`. Success prints
    `ok   flags-server build (<n> tests)`. Failure prints `FAIL flags-server: <reason>` and the log
    path, then exits 1; usage errors exit 2.

  Run it. Expected: `FAIL flags-server: build failed`, because the classes don't exist yet.
- [ ] **Step 3: Implement** the files above.
  - The ff4j changesets copy `schema-ddl.sql`'s columns verbatim, without its `FF4J_AUDIT`.
  - **If `ff4j-store-springjdbc` fails on Spring 7**, use the spec's fallback: ff4j-core's
    `JdbcFeatureStore` and `JdbcPropertyStore` on a `TransactionAwareDataSourceProxy`. Record
    which one is used in the `Ff4jConfig` Javadoc.
- [ ] **Step 4: Find the failing tabs.** Run the console test. For every tab that fails (it reads
  ff4j's event repository), remove only its link in `views/view-navbar.html`, which ff4j's
  `ClassLoaderTemplateResolver` (`views/view-` prefix) resolves from the application's classes
  first. Name the hidden tabs in `ConsoleServletConfig`'s Javadoc. Rerun. Expected: all pass.
- [ ] **Step 5: Add the `platform` check.** `check_platform` in `scripts/check-skill.sh` fails
  when any of these holds:
  - a file named in this task's Files list is missing;
  - a copied core file other than `ErrorCode.java` differs from its kit source rendered with
    `{{root}}` = `com.elioo.flags`;
  - `P/gradle/libs.versions.toml`'s `spring-boot` or `ff4j` version differs from the kit's;
  - `P/build.gradle` names `ff4j-webapi`, `jersey` or `swagger`.

  Run `bash scripts/check-skill.sh all`. Expected: every part `ok`, including `ok   platform`.
- [ ] **Step 6:** Run `bash scripts/build-flags-server.sh`. Expected: `ok   flags-server build (<n> tests)`.
- [ ] **Step 7: Commit**

```bash
git add skills/elioo-java-style/decisions.md skills/elioo-java-style/platform scripts/build-flags-server.sh scripts/check-skill.sh
git commit -m "feat(flags-server): P47 skeleton, ff4j stores on Postgres and the console, proved

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

### Task 2: Sign-in, accounts table and bootstrap admin (chain 3)

**Files:**
- Create `J/config/SecurityConfig.java`. It holds chain 3 only:
  - form login with `/login` as the login page;
  - `/actuator/health` and `/login` are open, and everything else needs an authenticated user;
  - CSRF tokens are on, except for `/ff4j-console/**`;
  - `/logout` takes a POST.
- Create the account classes: `J/account/ConsoleUser.java`, `ConsoleUsers.java`,
  `ConsoleUserDetailsService.java`, `BootstrapAdmin.java` and `LoginController.java`.
- Create the page templates `P/src/main/resources/templates/layout.html` (shared header: the
  navigation and a sign-out POST form) and `login.html`.
- Modify `P/build.gradle`: add `spring-boot-starter-security`, and add
  `spring-boot-starter-security-test` to the integration suite.
- Create `IT/ConsoleSession.java`, a test-only helper on the JDK `HttpClient` with a cookie
  manager.
- Modify `IT/ConsoleTabsIntegrationTest.java` so it signs in first.
- Create `IT/SignInIntegrationTest.java`.

**Interfaces (Produces):**

```java
public record ConsoleUser(UUID id, String username, String passwordHash, boolean enabled,
        boolean mustChangePassword, int failedAttempts, Instant lockedUntil) {}
public class ConsoleUsers {                                   // JdbcClient over flags.console_user
    public Optional<ConsoleUser> findByUsername(String username);
    public List<ConsoleUser> listAll();                        // ordered by username
    public long count();
    public ConsoleUser create(String username, String passwordHash, boolean mustChangePassword, String createdBy);
    public void setPassword(UUID id, String passwordHash, boolean mustChangePassword);
    public void setEnabled(UUID id, boolean enabled);
    public int recordFailure(String username);                 // atomic +1, returns the new count
    public void lock(String username, Instant until);           // also resets failedAttempts to 0
    public void recordSuccess(String username);                 // failedAttempts 0, lockedUntil null
}
// ConsoleUserDetailsService: username lower-cased; enabled -> isEnabled; lockedUntil after now(clock) -> !isAccountNonLocked
@Bean PasswordEncoder passwordEncoder();   // new BCryptPasswordEncoder(12)
// BootstrapAdmin (ApplicationRunner): no account and both bootstrap values set -> create, mustChangePassword=true;
// no account and either value blank -> IllegalStateException naming FLAGS_BOOTSTRAP_ADMIN_USERNAME/_PASSWORD; accounts exist -> nothing
// ConsoleSession (test): static ConsoleSession signIn(String baseUrl, String user, String password);
//   HttpResponse<String> get(String path); HttpResponse<String> get(String path, Map<String,String> headers);
//   HttpResponse<String> postForm(String path, Map<String,String> fields);  // adds _csrf from the last page that had one
```

- [ ] **Step 1: Write the failing tests** (`SignInIntegrationTest`):
  - `anonymousConsoleRedirectsToLogin`: `/ff4j-console/` answers 302 with `Location` ending in
    `/login`.
  - `bootstrapAdminCreatedOnceWhenNoAccountExists`: one row for `admin` with
    `must_change_password = true` and a hash starting `$2a$12$`. A second `BootstrapAdmin.run`
    adds nothing.
  - `noAccountAndNoBootstrapAdminRefusesStartup`: an `ApplicationContextRunner` over
    `BootstrapAdmin` with an empty table and blank values fails, and the message names both
    variables.
  - `wrongPasswordStaysOnLogin`: the POST is redirected to `/login?error`.
  - `signedInAdminReachesTheConsole`: the console answers 200.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL (the new tests).
- [ ] **Step 3:** Implement. Use `ConsoleSession` in `ConsoleTabsIntegrationTest`.
- [ ] **Step 4:** Run `bash scripts/build-flags-server.sh` and `bash scripts/check-skill.sh platform hygiene`.
  Expected: both `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): form sign-in over local accounts, bootstrap admin`.

### Task 3: Audit trail and the audited stores, with group switches per feature (§5.5a, §5.7)

**Files:**
- Create the audit classes: `J/audit/Actor.java`, `ActorType.java`, `TargetType.java`,
  `AuditEvent.java`, `AuditQuery.java` and `AuditTrail.java`.
- Create the store classes: `J/store/AuditedFeatureStore.java`, `AuditedPropertyStore.java`,
  `FeatureState.java`, `PropertyState.java` and `RegisteredFlags.java`.
- Modify `J/config/Ff4jConfig.java`: `featureStore` and `propertyStore` return the decorators.
- Create the tests `IT/AuditedFeatureStoreIntegrationTest.java` and
  `IT/AuditedPropertyStoreIntegrationTest.java`.

**Interfaces (Produces):**

```java
public enum ActorType { USER, REGISTRATION, SYSTEM }
public enum TargetType { FEATURE, PROPERTY, GROUP, ACCOUNT, SIGN_IN }
public record Actor(String name, ActorType type) {
    public static final ScopedValue<Actor> BOUND = ScopedValue.newInstance();
    public static final Actor SYSTEM = new Actor("system", ActorType.SYSTEM);
    public static Actor registration(String service);   // "registration:" + service, REGISTRATION
    public static Actor current();   // BOUND if bound; else the authenticated, non-anonymous console user (USER); else SYSTEM
}
public record AuditEvent(UUID id, Instant at, String actor, ActorType actorType, String action,
        TargetType targetType, String target, String before, String after, String traceId) {}
public record AuditQuery(String target, String actor, LocalDate from, LocalDate to, int page) {
    public static final int PAGE_SIZE = 50;
}
public class AuditTrail {                   // JdbcClient, Clock, JsonMapper; id = Ids UUIDv7; traceId from MDC traceId
    public void record(Actor actor, String action, TargetType targetType, String target, Object before, Object after);
    public List<AuditEvent> find(AuditQuery query);                  // newest first, PAGE_SIZE per page
    public boolean changedByUserSinceCreated(String featureUid);      // a USER row on FEATURE uid after its latest CREATE row
    public boolean createdOffByRegistration(String featureUid);       // its latest CREATE row is REGISTRATION with after.enable = false
}
public class RegisteredFlags {              // flags.flag_registration
    public enum Kind { ROUTE, SWITCH }
    public record RegisteredFlag(String uid, Kind kind, String service, Boolean released,
            Instant firstRegisteredAt, Instant lastRegisteredAt) {}
    public void touch(String uid, Kind kind, String service, Boolean released, Instant now); // upsert, first_registered_at kept
    public Set<String> unreleasedRoutes(String service);   // ROUTE rows of that service with released = false
    public List<RegisteredFlag> all();
}
public record FeatureState(String uid, boolean enable, String group, String description,
        List<String> permissions, String strategy, Map<String, String> strategyParams) {   // permissions sorted
    public static FeatureState of(Feature feature);
}
public record PropertyState(String name, String type, String value, List<String> fixedValues) {
    public static PropertyState of(Property<?> property);
}
public final class AuditedFeatureStore implements FeatureStore {
    public AuditedFeatureStore(FeatureStore delegate, AuditTrail audit, RegisteredFlags registered, TransactionOperations tx);
}
public final class AuditedPropertyStore implements PropertyStore {
    public AuditedPropertyStore(PropertyStore delegate, AuditTrail audit, TransactionOperations tx);
}
```

Rules for the decorators:
- Reads pass through and write no row.
- Every mutating call runs in `tx.execute`. It reads `before`, delegates, reads `after`, then
  writes one row with `Actor.current()`.
- Feature actions: `CREATE`, `UPDATE`, `DELETE`, `ENABLE`, `DISABLE`, `GRANT_ROLE`,
  `REMOVE_ROLE`, `ADD_TO_GROUP` and `REMOVE_FROM_GROUP`. Property actions: `CREATE`, `UPDATE`
  and `DELETE`.
- `enableGroup` and `disableGroup` act feature by feature through the delegate:
  - each feature whose state changes gets a `FEATURE` row (`ENABLE`/`DISABLE`);
  - `enableGroup` skips every uid in `registered.unreleasedRoutes(group)`;
  - one `GROUP` row (`GROUP_ENABLE`/`GROUP_DISABLE`) has `after` =
    `{"changed":[…],"skippedUnreleased":[…]}`.
- `importFeatures` and `importProperties`: create or update each item, one row each.
- `clear()` and `createSchema()` throw
  `UnsupportedOperationException("<operation> is not available on this server")`, writing nothing.

- [ ] **Step 1: Write the failing tests:**
  - `consoleToggleWritesBeforeAndAfterWithTheUser`: signed in as `admin`, GET
    `/ff4j-console/features?op=disable&uid=x`. Expect one row: actor `admin` (`USER`), action
    `DISABLE`, target type `FEATURE`, target `x`, `before.enable=true`, `after.enable=false` and
    a `trace_id`.
  - `everyMutationWritesOneRow` (parameterized over the nine feature actions): exactly one row
    each, with its action.
  - `aFailedChangeWritesNoRow`: delete a missing uid; no row.
  - `aFailedAuditWriteRollsBackTheChange`: a target over 255 characters makes the audit insert
    fail; the feature is unchanged.
  - `groupDisableIsAuditedPerFeature`: 3 features, so 3 `FEATURE` rows and 1 `GROUP` row.
  - `groupEnableSkipsUnreleasedRoutes`: a route flag that `RegisteredFlags` holds as
    `released=false` stays off; the others are on; the `GROUP` row lists it under
    `skippedUnreleased`.
  - `clearAndCreateSchemaAreRefused`: both throw, the table counts are unchanged and no row is
    written. The console's `op=createSchema` and `op=clearCache` leave the tables as they were.
  - `readsWriteNoRows`.
  - `boundActorWins`: inside `ScopedValue.where(Actor.BOUND, Actor.registration("meds"))`, a
    create records actor `registration:meds` (`REGISTRATION`).
  - Property tests: `valueChangeWritesBeforeAndAfter`, `createAndDeleteAudited`,
    `clearRefused`.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it again. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): audit trail and audited ff4j stores; group switches per feature`.

### Task 4: Read API, the two token chains and the contract test (§5.2, §6.1)

**Files:**
- Create the API classes: `J/api/FlagReadController.java`, `FeatureJson.java`,
  `PropertyJson.java` and `StaticTokenFilter.java`.
- Modify `J/config/SecurityConfig.java`: add chains 1 and 2 (`@Order(1)` and `@Order(2)`), before
  chain 3.
- Create `P/src/integrationTest/java/com/elioo/flags/kit/core/flags/FlagDocument.java`, the kit's
  `Kcommon/FlagDocument.java` rendered with `{{root}}` = `com.elioo.flags.kit`.
- Create the tests:
  - `P/src/integrationTest/java/com/elioo/flags/kit/core/flags/ReadContractIntegrationTest.java`;
  - `IT/SecurityChainsIntegrationTest.java`;
  - `P/src/test/java/com/elioo/flags/api/StaticTokenFilterTest.java`.
- Modify `scripts/check-skill.sh`: `check_platform` also fails when the `FlagDocument` copy
  differs from the kit's rendered file.

**Interfaces (Produces):**

```java
public record FeatureJson(String uid, boolean enable, String description, String group, List<String> permissions,
        Strategy flippingStrategy, Map<String, PropertyJson> customProperties) {    // nulls written out, as ff4j's group endpoint does
    public record Strategy(String type, Map<String, String> initParams) {}
    public static FeatureJson of(Feature feature);
}
public record PropertyJson(String name, String description, String type, String value, List<String> fixedValues) {
    public static PropertyJson of(Property<?> property);   // value as string; fixedValues sorted
}
// FlagReadController
@GetMapping("/ff4j/store/groups/{group}") List<FeatureJson> group(@PathVariable String group);   // empty -> AppException(NOT_FOUND)
@GetMapping("/ff4j/propertyStore/properties") List<PropertyJson> properties();
public final class StaticTokenFilter extends OncePerRequestFilter {
    public StaticTokenFilter(List<String> tokens, String authority);   // "FLAGS_READ" or "FLAGS_REGISTER"
    // "Bearer <t>": SHA-256 of t compared with MessageDigest.isEqual against every token's digest (no early exit);
    // a match sets an authenticated token with the authority; otherwise nothing (the entry point answers 401)
}
```

The token chains:
- 401 is written by `SecurityErrorWriter` with `AUTH_REQUIRED` and `WWW-Authenticate: Bearer`.
- The access-denied handler writes `SecurityErrorWriter.respondStatus(…, 404)`.
- Both chains are `STATELESS`, with CSRF off and no form login.

- [ ] **Step 1: Write the failing tests.**

  `ReadContractIntegrationTest`. Seed through the `FeatureStore` and `PropertyStore` beans,
  group `meds`:
  - `route.GET./api/v1/meds/patient/readings`, on;
  - `meds.dark`, off, permissions `[DOCTOR]`;
  - `meds.beta`, on, `WhiteListStrategy` `u1`;
  - `meds.expr`, an `ExpressionFlipStrategy` `meds.beta & meds.dark`;
  - the properties `meds.appointment.cancellation` = `refund` with fixed values `[plain, refund]`,
    `other.x` = `1`, and a `PropertyInt` `meds.page-size` = `20`.

  The tests:
  - `groupAnswerParsesIntoTheSameSnapshot`: `FlagDocument.parse(group, "[]")`. The feature keys
    equal the seeded ones; `isEnable` and the permissions match; `meds.beta`'s strategy is a
    `WhiteListStrategy`; `meds.expr` is a `DeferredStrategy` whose `className()` is ff4j's
    expression class.
  - `propertiesAnswerParsesIntoTheSameSnapshot`: properties as strings (`"20"` for the int).
  - `forServiceKeepsOnlyTheServicesSwitches`: `FlagDocument.forService("meds", …)` drops
    `other.x`.
  - `emptyOrUnknownGroupIs404`.
  - `otherPathsUnderFf4jAre404WithAToken`: each of these answers 404 and the store is unchanged:
    GET `/ff4j/store/features`, POST `/ff4j/store/clear`, POST `/ff4j/store/groups/meds`, PUT
    `/ff4j/propertyStore/properties`.

  `SecurityChainsIntegrationTest`:
  - `readWithoutOrWithAWrongTokenIs401`: no header, a wrong token, the register token, and
    `Basic …`; each answers 401 `AUTH_REQUIRED`.
  - `secondReadTokenWorks`: rotation.
  - `registrationPathRefusesTheReadTokenAndNoToken`: 401 both.
  - `tokensNeverReachALogLine`: capture the logs during calls with every token; no token
    substring appears.
  - `tokenChainsSetNoSessionCookie`.
  - `healthIsOpenAndUp`: includes the `db` component.

  `StaticTokenFilterTest`: `matchesEitherToken`,
  `rejectsPrefixSuffixAndCaseVariants`, `ignoresOtherSchemes`.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement. Reuse no ff4j-webapi bean: the records mirror its JSON, and the
  contract test decides correctness (§9).
- [ ] **Step 4:** Run `bash scripts/build-flags-server.sh` and `bash scripts/check-skill.sh platform`.
  Expected: `ok` for both.
- [ ] **Step 5:** Commit `feat(flags-server): read API in the client's contract, token chains, contract test with FlagDocument.parse`.

### Task 5: Origin check, cookies and security headers (§6.3, §6.4)

**Files:**
- Create `J/console/OriginCheckFilter.java`.
- Modify `J/config/SecurityConfig.java` (headers, and the origin filter on `/ff4j-console/**`)
  and `P/src/main/resources/application.properties` (the session cookie settings).
- Create the tests `P/src/test/java/com/elioo/flags/console/OriginCheckFilterTest.java` and
  `IT/BrowserGuardsIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class OriginCheckFilter extends OncePerRequestFilter {
    // for /ff4j-console/** only: when the request has parameter "op" or a method other than GET,
    // and Origin (else Referer) is present and its scheme://host[:port] is not the request's own
    // (as forwarded headers make it), answer 403 through SecurityErrorWriter (AUTH_FORBIDDEN); otherwise pass.
    // "Origin: null" counts as present and foreign.
}
```

The headers:
- On every page: `X-Frame-Options: DENY` and `X-Content-Type-Options: nosniff`.
- CSP on our pages: `default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'`.
- CSP on `/ff4j-console/**`: `default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; form-action 'self'; base-uri 'none'`.
  ff4j's pages use inline scripts and styles.

The session cookie: `server.servlet.session.cookie.http-only=true`,
`secure=${FLAGS_COOKIE_SECURE:true}`, `same-site=strict`, and
`server.servlet.session.timeout=${FLAGS_SESSION_IDLE:30m}`.

- [ ] **Step 1: Write the failing tests.**

  `OriginCheckFilterTest`, a table test with the expected answer for each row:

  | Request | Answer |
  |---|---|
  | GET without `op` | passes |
  | GET `op=disable` with no `Origin` and no `Referer` | passes |
  | the same, with a same-origin `Origin` | passes |
  | `Origin: https://other.example` | 403 |
  | `Origin: null` | 403 |
  | no `Origin`, `Referer` from another host | 403 |
  | POST, same origin | passes |
  | POST from another origin | 403 |
  | same origin computed from `X-Forwarded-Proto`/`X-Forwarded-Host` | passes |
  | a path outside the console | never checked |

  `BrowserGuardsIntegrationTest`:
  - `crossSiteToggleIsRefusedAndChangesNothing`: 403, the feature still on, and no audit row.
  - `sessionCookieIsHttpOnlySecureSameSiteStrict`.
  - `cookieSecureFollowsFlagsCookieSecure`: with `FLAGS_COOKIE_SECURE=false`, there is no
    `Secure`.
  - `headersOnPagesAndConsole`: the exact CSP strings above.
  - `ourPagesRequireCsrf`: POST `/logout` without `_csrf` answers 403.
  - `consoleFormsWorkWithoutCsrf`: the console's `op=update` POST, same origin, changes the
    description.
  - `sessionIdleDefaultsTo30Minutes`: `ServerProperties.getServlet().getSession().getTimeout()`
    is `PT30M`.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it again. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): console origin check, strict cookies, security headers`.

### Task 6: Account guards and our account pages (§6.2)

**Files:**
- Create the account classes: `J/account/PasswordPolicy.java`, `AccountService.java`,
  `AccountStateFilter.java`, `SignInEvents.java`, `ConsoleUserMdcFilter.java`,
  `PasswordController.java` and `AdminUsersController.java`.
- Create the templates `templates/password.html` and `users.html`.
- Modify `J/account/BootstrapAdmin.java` (it validates with `PasswordPolicy`),
  `J/config/SecurityConfig.java` (the two filters and the logout handler) and
  `IT/ConsoleSession.java` (`signIn` completes a forced password change when it is redirected to
  `/account/password`, with a new password given by the caller).
- Create the tests `P/src/test/java/com/elioo/flags/account/PasswordPolicyTest.java` and
  `IT/AccountsIntegrationTest.java`.

**Interfaces (Produces):**

```java
public final class PasswordPolicy {
    public static final int MIN_LENGTH = 12;
    public static final int MAX_BYTES = 72;            // bcrypt reads no further
    public List<String> violations(String username, String password, String current); // empty = ok; messages never contain the password
}
public class AccountService {   // every change audited, actor Actor.current(), target type ACCOUNT, before/after without any hash
    public ConsoleUser create(String username, String temporaryPassword);          // ACCOUNT_CREATE, mustChangePassword
    public void changeOwnPassword(String username, String current, String next);    // PASSWORD_CHANGE
    public void resetPassword(UUID id, String temporaryPassword);                   // PASSWORD_RESET, mustChangePassword, unlocks
    public void disable(UUID id, String actingUsername);   // ACCOUNT_DISABLE; refuses own account and the last enabled one
    public void enable(UUID id);                           // ACCOUNT_ENABLE
}
// SignInEvents (@EventListener on Spring Security's authentication events and the logout handler):
//   success -> recordSuccess + SIGN_IN row; bad credentials -> recordFailure, SIGN_IN_FAILED row,
//   5th consecutive -> lock(now + 15 min) + LOCKED row; locked or disabled -> SIGN_IN_FAILED row; logout -> SIGN_OUT row.
//   Target = the username as typed, lower-cased, at most 64 characters, control characters as '_'.
// AccountStateFilter (chain 3, after authentication): reads the signed-in row on each request;
//   disabled or missing -> invalidate the session, redirect /login; mustChangePassword -> redirect
//   /account/password for every path but /account/password, /logout and the console's static assets.
// ConsoleUserMdcFilter: MDC "consoleUser" = the signed-in username for the request, removed after.
// Pages: GET/POST /account/password; GET /admin/users; POST /admin/users (create),
//   POST /admin/users/{id}/disable, /enable, /reset-password. No delete mapping exists.
```

Usernames match `^[a-z0-9._-]{3,64}$`, which is also the table's `CHECK`.

- [ ] **Step 1: Write the failing tests.**

  `PasswordPolicyTest`:
  - `atLeast12Characters`: 11 is refused, 12 is accepted;
  - `notTheUsernameIgnoringCase`;
  - `newDiffersFromCurrent`;
  - `passwordOver72BytesIsRefused` (Review Focus 3): 73 ASCII characters, and 30 × `€` (90
    bytes), are refused;
  - `messagesNeverContainThePassword`.

  `AccountsIntegrationTest`. Its context has a test `Clock` bean the test can move.
  - `firstSignInMustChangePassword`: every page redirects to `/account/password` until the change;
    after it, the console answers 200.
  - `fiveFailuresLockFor15Minutes`: the 6th attempt, with the right password, is refused; there
    are 5 `SIGN_IN_FAILED` rows and 1 `LOCKED` row. After the clock moves +15 min, sign-in works.
  - `successResetsTheFailureCount`.
  - `signInAndSignOutAreAudited`.
  - `createdAccountMustChangeItsTemporaryPassword`: the `ACCOUNT_CREATE` row has no `$2a$`
    anywhere.
  - `disabledAccountCannotSignInAndItsSessionEnds`: its open session is redirected to `/login` on
    its next request.
  - `cannotDisableOwnAccount` and `lastEnabledAccountCannotBeDisabled` (Review Focus 4): both are
    refused with a message on the page, and the row is unchanged.
  - `resetPasswordForcesAChangeAndUnlocks`.
  - `accountsAreNeverDeleted`: POST `/admin/users/{id}/delete` answers 404 or 405; the row count is
    unchanged.
  - `bootstrapPasswordMustPassThePolicy`: an 11-character bootstrap password refuses startup.
  - `consoleUserOnLogLinesNeverUserId`: a console request's JSON log line has
    `consoleUser=admin` and no `userId`.
  - `passwordsAndHashesNeverLogged`.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it again. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): local account guards — policy, lockout, forced change, disable, audit`.

### Task 7: The registration endpoint (§5.3)

**Files:**
- Create the API classes: `J/api/RegistrationController.java`, `RegistrationRequest.java`,
  `RegistrationResult.java`, `Registrar.java` and `BodyLimitFilter.java`.
- Modify `J/core/validation/ErrorCode.java` (add `REQUEST_TOO_LARGE(413, "Request too large")`)
  and `J/config/SecurityConfig.java` (`BodyLimitFilter` in chain 2, after the token filter).
- Create the tests `P/src/test/java/com/elioo/flags/api/RegistrationRequestTest.java` and
  `RegistrarTest.java`, and `IT/RegistrationIntegrationTest.java`.

**Interfaces (Produces):**

```java
public record RegistrationRequest(String service, List<Route> routes, List<Switch> switches) {
    public record Route(String flag, Boolean released) {}
    public record Switch(String name, List<String> variants, @JsonProperty("default") String defaultVariant) {}
    public List<String> violations();   // "field: rule" each, e.g. "routes[3].flag: longer than 100 characters"; never a value
}
public record RegistrationResult(int created, int released, int unchanged) {}
public class Registrar {
    public Registrar(FeatureStore features, PropertyStore properties, RegisteredFlags registered,
                     AuditTrail audit, TransactionOperations tx, JdbcClient jdbc, Clock clock);
    public RegistrationResult register(RegistrationRequest request);
}
@PostMapping(path = "/flags/registrations", consumes = APPLICATION_JSON_VALUE)
RegistrationResult register(@RequestBody RegistrationRequest request);   // violations -> AppException(FIELD_INVALID, joined)
public final class BodyLimitFilter extends OncePerRequestFilter {
    public static final int MAX_BYTES = 262_144;
    // Content-Length > MAX_BYTES -> 413 REQUEST_TOO_LARGE at once; otherwise read at most MAX_BYTES + 1,
    // more -> 413; else continue with the bytes read (a wrapped request)
}
```

Validation rules. Each failure is one violation, and none writes anything:
- `service` matches `^[a-z][a-z0-9-]{0,62}$`.
- `routes` and `switches` may be empty but not null.
- Route `flag`: starts with `route.`, at most 100 characters, no duplicate; `released` is not
  null.
- Switch `name`: starts with `<service>.`, at most 100 characters, no duplicate.
- `variants`: not empty; each one non-blank, at most 255 characters and without a comma (ff4j
  joins fixed values with commas); all of them joined with `,` at most 1000 characters.
- `default` is one of the variants.

`register` runs in one `tx.execute`, inside
`ScopedValue.where(Actor.BOUND, Actor.registration(service))`. It starts with
`SELECT pg_advisory_xact_lock(hashtext(:service))`, so registrations of one service run one at a
time. Then:
1. Create each missing route flag, as a `Feature(flag, released, null, service)`.
2. Release a route that is registered `released` and whose flag is off, when
   `createdOffByRegistration(flag)` holds and `changedByUserSinceCreated(flag)` does not:
   `features.enable(flag)`.
3. Create each missing switch, as a `PropertyString(name, default, Set.copyOf(variants))`.
4. For an existing switch, add only the variants it lacks (`updateProperty`), keeping its value;
   it counts as unchanged.
5. `registered.touch(...)` for every uid.

- [ ] **Step 1: Write the failing tests.**

  `RegistrationRequestTest`, one test per rule above:
  - `serviceMustBeAGroupName`;
  - `flagMustStartWithRoute`;
  - `flagLongerThanTheUidColumnIsRefused` (Review Focus 2: 101 characters);
  - `switchMustStartWithTheService`;
  - `defaultMustBeAVariant`;
  - `variantWithACommaIsRefused`;
  - `fixedValuesOver1000CharactersAreRefused` (Review Focus 2);
  - `duplicatesAreRefused`;
  - `violationsNeverEchoValues`.

  `RegistrarTest`. It uses ff4j's `InMemoryFeatureStore` and `InMemoryPropertyStore`, Mockito for
  `RegisteredFlags`, `AuditTrail` and `JdbcClient`, and `TransactionOperations.withoutTransaction()`.
  - `missingReleasedRouteIsCreatedOn`, `missingUnreleasedRouteIsCreatedOff`,
    `routeIsCreatedInTheServicesGroup`;
  - `missingSwitchIsCreatedWithItsDefaultAndFixedValues`;
  - `existingFlagIsNeverChanged`, `existingSwitchValueIsNeverChanged`;
  - `switchGainsANewVariantItsValueUntouched`, `variantsAreNeverRemoved`;
  - `releaseRuleSwitchesOnAnUntouchedRegistrationCreatedFlag`;
  - `releaseRuleLeavesAFlagAPersonChanged`;
  - `releaseRuleIgnoresChangesBeforeTheFlagWasRecreated`: a person's row exists before the latest
    CREATE, so the flag is released;
  - `everyRegisteredUidIsTouched`;
  - `answerCountsCreatedReleasedUnchanged`.

  `RegistrationIntegrationTest`:
  - `registrationIsAuditedAsTheService`: `CREATE` rows, actor `registration:appointments`, type
    `REGISTRATION`.
  - `concurrentRegistrationsOfOneServiceCreateEachFlagOnce` (Review Focus 1): two threads post the
    same body together; both answer 200, and there is one `CREATE` row per flag.
  - `badInputIs400AndWritesNothing`: the envelope `FIELD_INVALID` and its detail; the tables and
    audit are unchanged.
  - `bodyOver256KbIs413`, with a `Content-Length`.
  - `chunkedBodyOver256KbIs413` (Review Focus 5): no `Content-Length`; the answer is 413
    `REQUEST_TOO_LARGE`.
  - `releaseShowsOnTheReadApi`: register a route unreleased (the read API shows `enable:false`),
    then released (`enable:true`, `released:1`).
  - `groupEnableAfterRegistrationKeepsUnreleasedOff`: end to end with Task 3's rule.
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it again. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): create-only registration with the release rule`.

### Task 8: The stale page and the audit page (§5.5, §5.7)

**Files:**
- Create `J/console/StaleController.java`, `J/console/StaleFlags.java`,
  `J/audit/AuditController.java`, and the templates `templates/stale.html` and `audit.html`.
- Create the tests `IT/StalePageIntegrationTest.java` and `IT/AuditPageIntegrationTest.java`.

**Interfaces (Produces):**

```java
public record StaleReport(List<Entry> notRegisteredRecently, List<Entry> neverRegistered, List<Entry> releasedRouteOff) {
    public record Entry(String uid, String kind, String service, Instant lastRegisteredAt, String consoleLink) {}
}
public class StaleFlags {
    public StaleFlags(FeatureStore features, PropertyStore properties, RegisteredFlags registered,
                      FlagsServerProperties settings, Clock clock);
    public StaleReport report();
    // notRegisteredRecently: in store and registered, lastRegisteredAt before now - staleAfter
    // neverRegistered: in store (feature or property) with no flag_registration row
    // releasedRouteOff: ROUTE rows with released = true whose feature exists and is off
    // consoleLink: "/ff4j-console/features" for a feature, "/ff4j-console/properties" for a property
}
@GetMapping("/flags/stale") String stale(Model model);
@GetMapping("/audit") String audit(@RequestParam(required = false) String target, @RequestParam(required = false) String actor,
        @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
        @RequestParam(defaultValue = "0") int page, Model model);   // AuditTrail.find; target is a literal "contains", actor exact, dates UTC inclusive
```

- [ ] **Step 1: Write the failing tests.**

  `StalePageIntegrationTest`. Set `last_registered_at` through `ownerJdbc()`.
  - `notRegisteredFor30DaysIsListed`: 31 days is listed; 29 days is not.
  - `neverRegisteredIsListed`.
  - `releasedRouteSwitchedOffIsListed`.
  - `healthyRegisteredFlagIsNotListed`.
  - `eachEntryLinksToTheConsole`.
  - `onlyGetExists`: POST `/flags/stale` with CSRF answers 405.
  - `anonymousIsRedirectedToLogin`.

  `AuditPageIntegrationTest`:
  - `newestFirst`.
  - `filtersByTargetActorAndDate`.
  - `targetFilterTreatsPercentAndUnderscoreLiterally`.
  - `pagesOf50`.
  - `valuesAreHtmlEscaped`: a description `<script>x</script>` shows escaped.
  - `onlyGetExists`: POST, PUT and DELETE `/audit` answer 405 (or 403 without CSRF).
- [ ] **Step 2:** Run `bash scripts/build-flags-server.sh`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run it again. Expected: `ok`.
- [ ] **Step 5:** Commit `feat(flags-server): stale flags page and read-only audit page`.

### Task 9: Client, common pieces: the registration document and its schedule (§5.4)

**Files:**
- Create `Kcommon/FlagRegistration.java` and `Kcommon/FlagRegistrar.java`.
- Modify `Kcommon/FlagsProperties.java` and `Kcommon/FeatureSwitches.java`.
- Tests: create `FlagRegistrationTest.java` and `FlagRegistrarTest.java`; modify
  `FlagsPropertiesTest.java` and `FeatureSwitchesTest.java` (all under `S/kit/common/src/test/java/{{rootPath}}/core/flags/`).
- Modify `scripts/check-skill.sh`: `KIT_COMMON_FILES` gains the four new files.

**Interfaces (Produces):**

```java
public record FlagRegistration(String service, List<Route> routes, List<Switch> switches) {
    public static final String PATH = "/flags/registrations";
    public record Route(String flag, boolean released) {}
    public record Switch(String name, List<String> variants, String defaultVariant) {}   // name = "<service>.<name>"
    public String toJson();   // {"service":…,"routes":[{"flag":…,"released":…}],"switches":[{"name":…,"variants":[…],"default":…}]}
                              // routes sorted by flag, switches by name, variants sorted
}
public final class FlagRegistrar {
    public FlagRegistrar(Supplier<FlagRegistration> registration, String registerToken, Duration interval, Clock clock);
    public static FlagRegistrar off();          // never due, logs nothing
    public boolean due();                       // token set and (never succeeded or now >= lastSuccess + interval)
    public FlagRegistration registration();     // the supplier's current document
    public String token();
    public void succeeded();                    // INFO "Flags registered: routes={}, switches={}"
    public void failed(Throwable error);        // first failure of a run: one WARN "Flag registration failing, retrying on the next refresh: error={}"
                                                // (FlagSnapshotUpdater.errorCode: status, TIMEOUT or the class); later ones DEBUG
}
// FlagsProperties gains `@NotNull Duration registrationInterval` (>= 1 ms), with @ConstructorBinding on the canonical constructor;
//   the old 4-argument constructor stays and passes 24 h.
// FlagsProperties.Server gains `String registerToken` (blank = none, "***" in toString); the old 4-argument constructor stays.
// FeatureSwitches gains: public List<FlagRegistration.Switch> registered();   // every switch choose(...) made, by full name
```

When it is built without a token, `FlagRegistrar` logs one INFO line:
`Flag registration off: no elioo.flags.server.register-token`.

- [ ] **Step 1: Write the failing tests:**
  - `FlagRegistrationTest`:
    - `jsonHasTheServersShape`: equal to a fixed JSON string;
    - `sortedAndDistinct`.
  - `FlagRegistrarTest`, with a mutable clock:
    - `dueRightAwayThenOncePerInterval`;
    - `failureKeepsItDue`;
    - `oneWarnPerFailureRunWithTheCodeOnly`: three failures make one WARN `HTTP_500`, and the
      body marker never appears;
    - `noTokenNeverDueOneInfo`;
    - `offNeverDue`.
  - `FlagsPropertiesTest`:
    - `registrationIntervalDefaultsTo24h` (old constructor);
    - `registrationIntervalBelowOneMilliRefused`;
    - `registerTokenNeverInToString`.
  - `FeatureSwitchesTest.registeredListsEveryChosenSwitch`: full name, sorted variants, default.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --stack servlet --kit-only`. Expected: compile
  failure.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `--kit-only` on both stacks, then `bash scripts/check-skill.sh kit hygiene`.
  Expected: `ok`, with counts reported.
- [ ] **Step 5:** Commit `feat(kit): flag registration document and schedule (P47)`.

### Task 10: Client, servlet: register after the fetch

**Files:**
- Modify `Kservlet/FeatureGateMapping.java`, `ServletFlagRefresher.java` and
  `FeatureFlagsConfig.java`.
- Modify the `elioo.flags.*` block of `S/kit/servlet/src/main/resources/application.properties`.
  Add each line with its reason:
  - `elioo.flags.server.register-token=${FLAGS_SERVER_REGISTER_TOKEN:}`;
  - `elioo.flags.registration-interval=${FLAGS_REGISTRATION_INTERVAL:24h}`.
- Tests: create `S/kit/servlet/src/test/java/{{rootPath}}/core/flags/ServletFlagRegistrationTest.java`;
  modify `FeatureGateWiringTest.java`.
- Modify `scripts/check-skill.sh`: `KIT_SERVLET_FILES` gains the new test.

**Interfaces:**
- Consumes: Task 9's `FlagRegistration`, `FlagRegistrar` and `FeatureSwitches.registered()`.
- Produces:

```java
// FeatureGateMapping
public List<FlagRegistration.Route> registeredRoutes();
// every mapping whose handler bean type is outside org.springframework.* and org.springdoc.*;
// each path pattern x each declared method -> RouteGateRule.routeFlag; released = no UnreleasedCondition
// (its condition.route's patterns for an unreleased one); a mapping that declares no method is skipped (one DEBUG)
// ServletFlagRefresher
public ServletFlagRefresher(RestClient.Builder builder, FlagsProperties properties, String service,
                            FlagSnapshotUpdater updater, FlagRegistrar registrar);   // the 4-argument one passes FlagRegistrar.off()
// refreshOnce(): the fetch as today; then, in its own try, if registrar.due(): POST FlagRegistration.PATH,
// JSON, Authorization: Bearer <register token> (replacing the read token), within the call deadline;
// 2xx -> succeeded(), else failed(FetchFailure.status(code)); a timeout -> failed(FetchFailure TIMEOUT)
// FeatureFlagsConfig: @Bean FlagRegistrar flagRegistrar(...) only with elioo.flags.enabled=true; its supplier reads the
// FeatureGateMapping bean's registeredRoutes() and FeatureSwitches.registered() when called
```

- [ ] **Step 1: Write the failing tests.**

  `ServletFlagRegistrationTest`. It uses WireMock as the server, serving the fixtures like
  `ServletFlagRefresherTest`, and a fixed registration supplier.
  - `registersAfterTheFirstFetch`: the POST body `equalToJson` the document, with
    `Authorization: Bearer <register token>` and `Content-Type: application/json`. The GETs still
    carry the read token.
  - `noRegisterTokenSendsNothingAndLogsOneInfo`.
  - `failedRegistrationIsRetriedOnTheNextRefresh`: 500, then 200, makes two POSTs and one WARN
    `HTTP_500`; the body marker is never logged.
  - `registersAgainOnlyAfterTheInterval`: three refreshes inside the interval send 1 POST; after
    the clock moves +24 h, the total is 2.
  - `registrationNeverDelaysTheFetch`: the POST stalls past the deadline. The snapshot was
    replaced before the POST started, and there is one WARN `TIMEOUT`.
  - `contextStartsWhileTheServerIsDown`.

  `FeatureGateWiringTest.registeredRoutesListEveryControllerRoute`. The test controller has:
  - a GET route `/api/v1/meds/patient/a`;
  - an `@Unreleased` POST route `/api/v1/meds/patient/b/{id}`;
  - a mapping with no method, which is excluded;
  - Boot's error controller, also excluded.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --stack servlet --kit-only`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-sample.sh --stack servlet`, then `--kit-only` and
  `--up`. Then run `bash scripts/check-skill.sh all`. Expected: all `ok`, counts reported.
- [ ] **Step 5:** Commit `feat(kit): servlet services register routes and switches with the flags server`.

### Task 11: Client, reactive: register after the fetch, functional routes included

**Files:**
- Modify `Kreactive/FeatureGateMapping.java`, `FeatureGate.java`, `ReactiveFlagRefresher.java`
  and `FeatureFlagsConfig.java`.
- Modify the `elioo.flags.*` block of `S/kit/reactive/src/main/resources/application.properties`,
  with the same two lines as Task 10.
- Tests: create `ReactiveFlagRegistrationTest.java`; modify `FeatureGateTest.java` and
  `FeatureGateWiringTest.java` (all under `S/kit/reactive/src/test/java/{{rootPath}}/core/flags/`).
- Modify `scripts/check-skill.sh`: `KIT_REACTIVE_FILES` gains the new test.

**Interfaces:**
- Consumes: Task 9.
- Produces:

```java
// FeatureGateMapping: public List<FlagRegistration.Route> registeredRoutes();   // the servlet rule, on WebFlux's mapping
// FeatureGate: public List<FlagRegistration.Route> registeredRoutes();          // functional routes from FunctionalRoutes:
//   every "<METHOD> <pattern>" key with a real method ("*" skipped), released = !unreleased.contains(key)
public ReactiveFlagRefresher(FlagsProperties properties, String service, FlagSnapshotUpdater updater, FlagRegistrar registrar);
// refreshOnce(): fetch.then(registerIfDue()), each with its own onErrorComplete; the POST goes on the elioo-flags
// WebClient with headers(h -> h.setBearerAuth(registerToken)) and the call deadline, on the refresher's scheduler
```

- [ ] **Step 1: Write the failing tests:**
  - `ReactiveFlagRegistrationTest`: the six tests of Task 10, by the same names.
  - `FeatureGateTest.registeredRoutesIncludeFunctionalRoutes`: a marked route is unreleased, an
    `.add()` route is released, and a route with no method is skipped.
  - `FeatureGateWiringTest.registeredRoutesListEveryControllerRoute`.
- [ ] **Step 2:** Run `bash scripts/build-sample.sh --kit-only`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `bash scripts/build-sample.sh` (reactive), then `--kit-only`, `--functional`
  and `--up`. Repeat the full run for `--stack servlet`, then run `bash scripts/check-skill.sh all`.
  Expected: all `ok`.
- [ ] **Step 5:** Commit `feat(kit): reactive services register routes (functional included) and switches`.

### Task 12: Operations: image, compose, README and the `--up` smoke test (§5.8, §7)

**Files:**
- Create `P/Dockerfile`: the kit's Dockerfile in its single-module form, with jar
  `flags-server.jar`.
- Create `P/docker-compose.yml`:
  - `flags-db`: `postgres:17-alpine`, database `flags`, user `flags_owner`, with `docker/init-db.sql`
    mounted;
  - `flags-server`: profile `app`, `image: ${IMAGE:-elioo-flags-server:local}`, with every
    `FLAGS_*` variable. The local tokens are 40-character strings, and `FLAGS_COOKIE_SECURE` is
    `"false"`.
- Create `P/src/main/resources/application-local.properties`:
  `elioo.flags-server.*` local values only where the environment gives none.
- Create `P/README.md`. It covers:
  - what the server is and its paths;
  - the environment variables table (every Global Constraints variable, with its default);
  - the database users, with the provisioning SQL for the owner and runtime roles, the database
    and `CONNECT`;
  - the first sign-in with the bootstrap admin;
  - token rotation (add the second value, move services, remove the old one);
  - what not to expose: internal network only, never routed by the gateway; `/ff4j/**`,
    `/flags/registrations` and `/ff4j-console/**` never public;
  - the console tabs hidden in Task 1;
  - the audit trail's retention (archived by a person with database access);
  - one replica, sessions in memory;
  - the two differences from a business service (§5.1).
- Create `tests/flags-server/up.sh`.
- Modify `scripts/build-flags-server.sh`: add `--up`. It builds, then
  `docker build -t elioo-flags-server:local build/flags-server`, then runs
  `bash tests/flags-server/up.sh build/flags-server`. Success prints `ok   flags-server --up`.

The steps of `up.sh`, each printed as `== <step>`, ending with `SMOKE OK`:
1. The image runs as uid 10001.
2. `docker compose --profile app up -d` (project `elioo-flags-smoke`, ports from environment
   variables); then `/actuator/health` is UP.
3. Sign in as the bootstrap admin with the CSRF token from `/login`, then complete the forced
   password change.
4. POST `/flags/registrations` for service `smoke`: a released route, an unreleased route and a
   switch. Expect 200 `{"created":3,"released":0,"unchanged":0}`.
5. The read API shows the routes on and off, and the properties show the switch.
6. The console's own request, `GET /ff4j-console/features?op=disable&uid=<released route>`, sent
   same-origin.
7. The read API shows it off.
8. The audit page lists `DISABLE` by the new admin.
9. The same toggle with `Origin: https://other.example` answers 403.
10. A second registration answers `{"created":0,…}`.
11. A trap tears the stack down on exit.

- [ ] **Step 1:** Write `up.sh`. Run `bash scripts/build-flags-server.sh --up`. Expected:
  `FAIL flags-server: smoke test failed` (no Dockerfile or compose yet).
- [ ] **Step 2:** Write the Dockerfile, compose, local properties and README.
- [ ] **Step 3:** Run `bash scripts/build-flags-server.sh --up`. Expected: `ok   flags-server --up`.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh all`. Expected: all `ok`. Extend
  `check_platform`'s required files with these, and a README phrase check for
  `FLAGS_READ_TOKENS`, `never routed by the gateway` and `CREATE ROLE`.
- [ ] **Step 5:** Commit `feat(flags-server): image, compose, README and the --up smoke test`.

### Task 13: Guide §15 "The flags server", SKILL.md, decisions and READMEs

**Files:**
- Modify `S/guide/15-feature-flags.md`:
  - Add `### The flags server` in the shared part, before `### Reactive`. It covers:
    - what the server is;
    - the read contract and the registration contract (create-only rules, the release rule, the
      answer);
    - that registration runs after start and every 24 h with `FLAGS_SERVER_REGISTER_TOKEN`;
    - deploying it from `platform/flags-server/` (its README);
    - internal network only and **never routed by the gateway**;
    - the stale page;
    - group switches never releasing unfinished APIs.
  - Add the configuration rows `elioo.flags.server.register-token` and
    `elioo.flags.registration-interval`.
  - Rewrite the release text under "The two refusals" and "Removing a flag" per §5.5b:
    - to release, switch the flag on in the console, then remove `@Unreleased` in the next
      release;
    - the flag stays as the route's incident switch;
    - delete a flag only from the stale list;
    - a flag deleted while its route exists comes back at the next registration.
  - Rules, all `(accepted: P47)`:
    - **Enforced (kit)**: registration after start and every interval; on failure one WARN with
      the status only, retried on the next refresh; never blocking. Named tests: the stack's
      `*FlagRegistrationTest`.
    - **Convention**: registration is create-only, with the release rule (`RegistrarTest` in
      `platform/flags-server`).
    - **Convention**: the flags server is internal-network only and never routed by the gateway.
    - The existing removal rule is amended to the §5.5b lifecycle.
- Modify `scripts/check-skill.sh`:
  - the §15 phrases gain `The flags server|/flags/registrations|register-token|never routed by the gateway|platform/flags-server`;
  - `check_skill`'s phrase list gains `platform/flags-server`.
- Modify `S/SKILL.md`, which must stay at 200 lines:
  - append to the `description:` line: `, or setting up the flags server (ff4j console) for a platform`;
  - extend the `kit/` bullet in place:
    `; \`platform/flags-server/\`: the flags server, copied whole when asked to set up the flags server or ff4j console (§15, its README)`.
- Regenerate `S/RULES.md`:
  `python3 scripts/rules-index.py skills/elioo-java-style/guide > skills/elioo-java-style/RULES.md`.
- Modify `S/kit/README.md`: the `core/flags` row mentions registration with the flags server.
- Modify `README.md` (repo root):
  - the layout gains `platform/` under the skill, `scripts/build-flags-server.sh` and
    `tests/flags-server/`;
  - decisions become `P1–P47`;
  - a Status bullet for P47, linking the spec and naming `bash scripts/build-flags-server.sh --up`.

- [ ] **Step 1:** Add the phrases to `check-skill.sh`, then run `bash scripts/check-skill.sh guide skill`.
  Expected: `FAIL guide: §15: missing phrase 'The flags server'` and
  `FAIL skill: missing phrase 'platform/flags-server'`.
- [ ] **Step 2:** Write the guide, SKILL.md and README changes. Regenerate `RULES.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all` and `wc -l skills/elioo-java-style/SKILL.md`.
  Expected: all `ok`, and `200`.
- [ ] **Step 4:** Commit `docs(skill): guide §15 the flags server; SKILL.md trigger; P47 in READMEs`.

### Task 14: `demo-servlet/` runs against the flags server

**Files (all under `demo-servlet/`, rendered with `{{root}}`=`com.elioo.appointment`, `{{service}}`=`appointment`, `{{role}}`=`patient`):**
- `gradle/libs.versions.toml`: `ff4j` and `openfeature`, plus the `ff4j-core` and
  `openfeature-sdk` libraries, as in the kit.
- `services/appointment/build.gradle`: the kit servlet's two flag lines.
- `services/appointment/src/main/java/com/elioo/appointment/core/flags/*`: every kit file under
  `Kcommon` and `Kservlet`, after Tasks 9 and 10.
- The matching `src/test/.../core/flags/*` files, `src/test/resources/flags/*`, and
  `src/integrationTest/.../integration/flags/FeatureGateIntegrationTest.java`.
- `core/security/CallerArgumentResolver.java` and `core/validation/ErrorCode.java`: brought to
  the kit's rendered files (`currentOrNull()`, `FEATURE_DISABLED`), keeping the demo's domain
  codes.
- `src/test/java/com/elioo/appointment/ArchitectureTest.java`: add the rule
  `domain_and_application_are_free_of_flags`.
- `src/main/resources/application.properties`: the kit servlet's `elioo.flags.*` block.
- `src/main/resources/application-local.properties`:
  `elioo.flags.enabled=${FLAGS_ENABLED:false}`, with the reason: the demo runs against the flags
  server in compose.
- `docker-compose.yml`:
  - `flags-db` (Task 12's settings, `docker/init-db.sql` mounted from
    `../skills/elioo-java-style/platform/flags-server/`);
  - `flags-server` (profile `app`, `image: ${FLAGS_SERVER_IMAGE:-elioo-flags-server:local}`,
    port `${FLAGS_PORT:-8091}`);
  - `appointment` gains `FLAGS_ENABLED: "true"`, `FLAGS_SERVER_BASE_URL: http://flags-server:8080`,
    `FLAGS_SERVER_TOKEN`, `FLAGS_SERVER_REGISTER_TOKEN`, `FLAGS_REFRESH_INTERVAL: 2s`, and a
    dependency on `flags-server`.
- `CLAUDE.md`: one line saying the demo reads its flags from the flags server, with the smoke
  command.
- Create `tests/flags-server/demo-up.sh <demo dir>`.
- Modify `scripts/build-flags-server.sh`: add `--demo <dir>`. It builds the server and its image,
  then runs `bash tests/flags-server/demo-up.sh <dir>`. Success prints `ok   flags-server --demo <dir>`.

The steps of `demo-up.sh`, ending with `SMOKE OK`:
1. Build the demo's image and bring compose up (profile `app`, project `elioo-demo-flags`). Wait
   for both healths UP.
2. A PATIENT token from the mock issuer.
3. `GET /api/v1/appointment/patient/doctors` answers 200.
4. Within 30 s, the flags server's read API (read token) lists
   `route.GET./api/v1/appointment/patient/doctors` in group `appointment`: the demo registered.
5. Sign in to the console and complete the forced password change.
6. Disable that flag with the console's own request.
7. Within 15 s the route answers 503 with `"code":"FEATURE_DISABLED"`.
8. Enable the flag.
9. Within 15 s the route answers 200.
10. Tear the stack down.

- [ ] **Step 1:** Write `demo-up.sh`. Run `bash scripts/build-flags-server.sh --demo demo-servlet`.
  Expected: FAIL, because the route never answers 503 (the demo has no flags client).
- [ ] **Step 2:** Make the demo changes.
- [ ] **Step 3:** Run `cd demo-servlet && ./gradlew build`. Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 4:** Run `bash scripts/build-flags-server.sh --demo demo-servlet`. Expected:
  `ok   flags-server --demo demo-servlet`.
- [ ] **Step 5:** Commit `feat(demo-servlet): flags client, registration and a switch-off smoke against the flags server`.

### Task 15: `demo/` (reactive) runs against the flags server, and final verification

**Files:** the Task 14 list, for `demo/`:
- the kit's `Kcommon` and `Kreactive` files and their tests, including
  `FeatureGateApiOnlyIntegrationTest`;
- `core/security/CallerContextFilter.java` and
  `core/adapter/in/web/GlobalExceptionHandler.java`, brought to the kit's rendered files (the
  caller attribute and `callerOf`, and the `Allow`/`Accept` response headers that P41 added);
- `ErrorCode` and `ArchitectureTest` as in Task 14;
- WireMock added to the service's test dependencies (the kit's line);
- the application properties, compose and `CLAUDE.md` as in Task 14.

- [ ] **Step 1:** Run `bash scripts/build-flags-server.sh --demo demo`. Expected: FAIL (no 503).
- [ ] **Step 2:** Make the demo changes.
- [ ] **Step 3:** Run `cd demo && ./gradlew build`. Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 4:** Run `bash scripts/build-flags-server.sh --demo demo`. Expected: `ok   flags-server --demo demo`.
- [ ] **Step 5: Final verification**, with every count reported:
  - `bash scripts/check-skill.sh all`;
  - `bash scripts/build-sample.sh` in every mode on both stacks: full, `--kit-only`,
    `--functional` (reactive) and `--up`;
  - every violation fixture on both stacks;
  - `bash scripts/build-flags-server.sh`, `--up`, `--demo demo` and `--demo demo-servlet`;
  - `./gradlew build` in both demos.

  Then a whole-branch review against the spec.
- [ ] **Step 6:** Commit `feat(demo): flags client, registration and a switch-off smoke against the flags server`.

---

## Self-review (done while writing)

- **Spec coverage:**

  | Spec | Task |
  |---|---|
  | §4 (no webapi) | Global Constraints, Task 1 `ClasspathTest` |
  | §5.1 | Tasks 1 and 12 |
  | §5.2 | Task 4 |
  | §5.3 | Task 7 |
  | §5.4 | Tasks 9–11 |
  | §5.5 | Task 8 |
  | §5.5a | Task 3 |
  | §5.5b | Task 13 |
  | §5.6 | Task 1, with the fallback in Step 3 |
  | §5.7 | Tasks 3, 6 and 8 |
  | §5.8 | Tasks 1, 5 and 12 |
  | §6.1 | Tasks 2 and 4 |
  | §6.2 | Tasks 2 and 6 |
  | §6.3 and §6.4 | Task 5 |
  | §7: skill location, README, guide, SKILL trigger, P47 | Tasks 1, 12 and 13 |
  | §7: tests | Tasks 1–11 |
  | §7: console tabs in the first task | Task 1 |
  | §7: script and `--up` | Tasks 1 and 12 |
  | §7: demos | Tasks 14 and 15 |
  | §8: Postgres down, answered 503 `DATABASE_ERROR` | Task 1's `ErrorCode` |
- **Types:** these are used with the same names and signatures across tasks:
  `Actor.current()`, `AuditTrail.changedByUserSinceCreated` and `createdOffByRegistration`,
  `RegisteredFlags.unreleasedRoutes` and `touch`, `FlagRegistration.Route` and `Switch`,
  `FlagRegistrar.due`, `succeeded` and `failed`, and `registeredRoutes()` on both mappings and
  `FeatureGate`.
- **Review Focus:** each item has its test in its owner task: 1 and 5 in Task 7, 2 in Task 7, 3
  and 4 in Task 6.
