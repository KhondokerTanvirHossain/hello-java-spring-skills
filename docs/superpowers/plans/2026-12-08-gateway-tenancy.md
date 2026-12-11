# Gateway tenancy (P51 at the gateway) implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The finished gateway (`skills/elioo-java-style/platform/gateway/`) serves tenants. It does
the following:
- runs route groups, each in one mode (`realm`, `organization`, `api-client`);
- keeps a copy of the tenant registry from `platform.tenant.v1`, and is not ready until it has read
  it once;
- resolves the tenant of every token from the introspection answer and that copy;
- refuses on status, mode and mismatch;
- adds a per-tenant rate limit;
- strips every tenant header a caller sends, and lets `X-Subject-Ref` through only where the spec
  allows it;
- signs web users in to the realm the host names.

Then both demos gain tenancy, and an `--up` smoke proves isolation, suspension, the api-client path
and offboarding end to end.

**Architecture:**
- **New package `com.elioo.gateway.tenant`:**
  - the tenant read model (a plain `kafka-clients` consumer feeding an in-memory directory);
  - route groups;
  - a pure resolver that turns (group, token claims, host) into a decision;
  - a `TenantGate` that `TokenCheckWebFilter` asks after an active verdict.
- **Small seams in existing code:**
  - `TokenVerdict.Active` gains the token's tenant claims;
  - a realm-routing `TokenCheck` picks the realm to introspect against;
  - the auth-host allowlist accepts the registry's realms;
  - the client-registration repository and authorization-request resolver become host-aware.
- **Opt-in.** Every tenancy bean is conditional on `elioo.tenancy.enabled=true`. With it off, no
  tenancy bean exists, every seam takes its old path, and the existing 379 gateway tests stay green
  unchanged.
- **Demos.** Tenancy is a compose overlay, `docker-compose.tenancy.yml`, beside each demo's
  unchanged `docker-compose.yml`. The plain demo and its gateway smoke stay single-tenant.

**Tech Stack:**
- Java 25, Spring Boot 4.1.3, Gradle 9.9.2.
- Spring Cloud Gateway server-webflux 5.1.0 and Spring Security (reactive), as built.
- `kafka-clients` (managed by Boot) for the tenant feed.
- Tests: WireMock 3.13.2 and Testcontainers 2.0.5 (Redis, Kafka) as the gateway's suites use them.
  `postgres:17-alpine`, Keycloak and the tenant registry in the `--up` smoke.

**Spec:** `docs/superpowers/specs/2026-12-08-multi-tenancy-design.md` (approved 2026-12-08). In
scope:
- T§5.2 (all of it);
- T§5.3, the gateway side;
- T§5.7, the gateway row and the activity row as the gateway produces it;
- T§5.8, the gateway bullet and the demos bullet;
- T§5.9, `callerTenantHeaderIsIgnored` at the gateway.

Shared names: `docs/superpowers/plans/2026-12-08-tenancy-analytics-contract.md` (the "contract").
Read both first. In this plan:
- "T§N" means the spec;
- "guide §N" means `skills/elioo-java-style/guide/NN-*.md`;
- "the gateway plan" means `docs/superpowers/plans/2026-12-04-gateway.md`, whose shapes this plan
  extends.

**Runs third:** after plan 1 (`2026-12-08-tenancy-kit.md`) and plan 2 (`2026-12-08-tenant-registry.md`).
Plan 4 (analytics) runs after it and builds on this plan's demo overlay and smoke.

## Global Constraints

**Where and how**
- Worktree `../hjss-worktrees/tenancy-analytics`, branch `feat/tenancy-analytics`. Plan 2's
  `feat/tenant-registry` must already be merged into it. No push.
- Every commit ends with the line `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- **Disk:** a controller stops when free disk drops under 5 GB
  (`df -Pk . | awk 'NR==2{print $4}'` < 5242880). Every smoke and image step checks it first, as
  `build-gateway.sh` already does.
- No employer, company, client or office product name in any file.
- Never open anything under `tests/behaviour/`.

**Opt-in**
- **Switch:** `elioo.tenancy.enabled` (env `ELIOO_TENANCY_ENABLED`), default `false`. Off means
  today's gateway byte for byte: same beans, same headers, same access line and same activity JSON.
- **Gateway settings:** under `elioo.gateway.tenancy.*`.

**Names from the contract (verbatim)**
- **Slug:** `[a-z][a-z0-9-]{1,30}`.
- **Claims:** `tenant_id` (the slug) and `tenant_mode` (`realm`, `organization` or `api-client`).
- **Header:** `X-Subject-Ref`, `[A-Za-z0-9._-]{1,128}`. The subject is `ref:<opaque id>`.
- **Topic:** `platform.tenant.v1`, compacted, key = slug. Its value is
  `{"id","name","modes":[..],"identity":{"realm","organizationId","clientIds":[..]},"hosts":[..],"placements":{..},"status","plan","offboarding":{..},"limits":{"requestsPerSecond":<int>},"updatedAt"}`.
- **Status:** `provisioning`, `active`, `suspended`, `offboarding` or `removed`.
- **Readiness:** not ready until `platform.tenant.v1` has been read to the end once. The health
  indicator's name is `tenantRegistry`.
- **Codes:**

  | Code | Status | Extra |
  |---|---|---|
  | `TENANT_NOT_READY` | 503 | `Retry-After: 5` |
  | `TENANT_SUSPENDED` | 403 | |
  | `TENANT_MODE_MISMATCH` | 403 | |

  A tenant route with no tenant is 401 `AUTH_REQUIRED`, and so is an unknown tenant.
- **Kafka:** the message header is `tenant-id`, and the key is `<slug>:<id>`.
- **Postgres:** `postgres:17-alpine`. Schemas are `t_<slug>`, with `-` turned into `_`.

**The gateway's fixed rules (P49) still hold**
- The gateway relays the caller's own token unchanged. It never mints a token and never adds a
  tenant header.
- There is no cache of any token verdict. Introspection runs on every request and fails closed.
- Readiness does not depend on Redis or the auth server.
- Refusals use the envelope (guide §8). The pool rule P36 still holds.

## Review Focus

1. **One identity claimed by two tenants:** two records name the same realm, host, organization or
   client id, through a registry bug or while a change is half applied. Nobody resolves through
   that identity (401), and one ERROR is logged per conflict. It must never be "the last record
   wins" (Task 2, `identityClaimedTwiceResolvesToNobody`).
2. **A realm the registry removed that Keycloak still serves:** its tokens are 401 before any
   introspection call (Task 5, `removedRealmIsRefusedWithoutIntrospection`).
3. **`X-Subject-Ref` arriving twice, in another letter case, or with a user token on an
   `api-client` group:**
   - never relayed with a user token;
   - two values on a client token are 400 `FIELD_INVALID`;
   - a header-name case trick reaches no service

   (Task 7, `subjectRefTwiceIs400`, `subjectRefWithUserTokenIsDropped`,
   `subjectRefLowercaseNameIsStillStripped`).
4. **Host variants:** `ACME.localhost:58080` and `acme.localhost` are one tenant. An unknown host is
   404 with no introspection call (Task 4, `hostMatchIgnoresCaseAndPort`,
   `unknownHostIs404WithoutIntrospection`).
5. **Kafka unreachable when the gateway starts:** the gateway stays not ready and never serves a
   tenant request from an empty copy. Once caught up, a later Kafka outage keeps it serving from
   its copy (Task 3, `kafkaDownAtStartStaysNotReady`, `kafkaDownAfterCatchUpKeepsServing`).

---

### Task 1: Prerequisites, kit copies re-rendered, baseline

**Files:**
- Modify (re-render only): the gateway's kit copies that plans 1 and 2 changed, listed by
  `bash scripts/check-skill.sh platform_gateway`. Expected: `MDCKeys.java`, `HeaderNames.java`
  (if changed), and `core/validation/ErrorCode.java` (the kit file plus `error-codes.txt`).
- `platform/gateway/error-codes.txt` is not changed: the tenant codes come through the kit's `ErrorCode`
  (plan 1 Task 6).

**Interfaces (Consumes, each checked in Step 1):**
- **Plan 1 (kit):**
  - `kit/common/src/main/java/{{rootPath}}/core/filters/MDCKeys.java` has
    `TENANT_ID = "tenantId"` (plan 1 Task 2);
  - the kit's `ErrorCode` has `TENANT_NOT_READY(503, …)`, `TENANT_SUSPENDED(403, …)` and
    `TENANT_MODE_MISMATCH(403, …)` (plan 1 Task 6);
  - `kit/common/tenancy/src/test/resources/tenancy/` holds the JSON Schema of `platform.tenant.v1`.
    The expected name is `platform.tenant.v1.schema.json`; this plan says "the tenant schema" for
    it;
  - `bash scripts/build-sample.sh --tenancy` renders a sample with the tenancy layer (plan 1 Task 1);
  - guide §18 exists (plan 1 Task 23), and names the Postgres bootstrap SQL
    `kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql` (roles `app_<service>`,
    `migrator_<service>`, `tenant_owner`, `ref_writer`, `ref_reader`, `tenant_platform`, and the schemas
    `no_tenant`, `ref` and `platform`) and the database-alias settings
    (`elioo.tenancy.platform-database`, `elioo.tenancy.databases.<alias>.*`);
  - the `migrate` run mode with watch's ready file `elioo.migrate.ready-file` (plan 1 Task 15) and the
    export answered in watch (plan 1 Task 17);
- **Plan 2:**
  - `platform/tenant-registry/` with `Dockerfile` and `README.md`. The README documents:
    - create tenant;
    - suspend;
    - offboard;
    - read one tenant's status;
    - the `platform-admin` token it wants;
    - the setting for the offboarding sweep interval, `REGISTRY_STEP_POLL` (plan 2 Task 1);
  - `scripts/build-tenant-registry.sh --image <tag>`;
  - `platform/tenant-registry/docker/context-db-bootstrap.sql`, which creates `tenant_provisioner` and runs
    after plan 1's bootstrap SQL;
  - `platform/kafka/strimzi/topics/platform.tenant.v1.yaml`, `platform.tenant-migration.v1.yaml`,
    `platform.tenant-command.v1.yaml` and `platform.tenant-command-result.v1.yaml` (plan 2 creates all
    four; this plan creates none);
  - the Keycloak overlay's per-realm run and organizations, every tenant mapper on the introspection
    answer, and the `organization` claim with ids (plan 2 Task 6);
  - a gateway client in every tenant realm, with the shared secret and redirect and post-logout URIs per
    host (see Ruling R6 in Task 5; plan 2 Task 7);
  - identity names (plan 2 R9): realm `t-<slug>`, API client `api-<slug>`, organization alias = slug;
  - the audit service storing `tenantId` from the activity record's `tenant-id` header (plan 2 Task 11).

**Ruling R22:** `error-codes.txt` stays the five P49 codes. The gateway gets the three tenant codes
through the drift-checked `ErrorCode` copy, which plan 1 Task 6 built. If they are missing, plan 1 is
incomplete: stop and report it, never add them here.

**Steps:**
- [ ] **Step 1: Check the prerequisites.** Each check must print the result shown; otherwise stop
  and report which plan is missing:
  - `grep -c 'TENANT_ID = "tenantId"' skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/filters/MDCKeys.java`
    prints `1`;
  - `ls skills/elioo-java-style/kit/common/tenancy/src/test/resources/tenancy/` lists the tenant
    schema;
  - `ls skills/elioo-java-style/platform/tenant-registry/{Dockerfile,README.md} scripts/build-tenant-registry.sh skills/elioo-java-style/platform/kafka/strimzi/topics/platform.tenant.v1.yaml`
    shows all four;
  - `grep -c 'TENANT_' skills/elioo-java-style/kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java`
    prints `3` (Ruling R22);
  - `ls skills/elioo-java-style/platform/kafka/strimzi/topics/platform.tenant-command{,-result}.v1.yaml skills/elioo-java-style/platform/tenant-registry/docker/context-db-bootstrap.sql`
    shows all three;
  - `grep -c 'GATEWAY_ORIGINS' skills/elioo-java-style/platform/keycloak/apply-overlay.sh` is 1 or more;
  - `ls skills/elioo-java-style/guide/18-*.md` shows one file;
  - `git log --oneline main..HEAD | grep -c tenant-registry` is 1 or more.

  If a name plan 2 chose differs from the one written here (the script, the README's calls), use
  plan 2's name wherever this plan uses the expected one, and list each substitution in this
  task's commit message.
- [ ] **Step 2:** Run `bash scripts/check-skill.sh platform_gateway`. Expected: `FAIL platform: kit
  drift in …`, naming each copy plan 1 changed.
- [ ] **Step 3:** Re-render each listed copy from the kit with `kit-values.env`: copy and render,
  do not retype. Apply Ruling R22.
- [ ] **Step 4:** Run `bash scripts/check-skill.sh platform_gateway`. Expected: `ok   platform`.
  Then run `bash scripts/build-gateway.sh`. Expected: `ok   gateway build (379 tests)`. This is
  the baseline every later task keeps; if the count differs, write it down and use it instead.
- [ ] **Step 5:** Commit `chore(gateway): kit copies re-rendered for tenancy (MDCKeys, ErrorCode)`.
  This task only checks and re-renders: it never adds or patches anything plans 1 and 2 own.

### Task 2: The tenant model and the directory

**Files:**
- Create in `services/gateway/src/main/java/com/elioo/gateway/tenant/`:
  - `TenantMode.java`, `TenantStatus.java` and `TenantRecord.java`;
  - `TenantRecordReader.java`;
  - `TenantDirectory.java`.
- Create `services/gateway/src/test/resources/tenancy/<the tenant schema>`: a copy, drift-checked.
- Create `services/gateway/src/test/resources/tenancy/tenant-record-example.json`. It holds one
  record of the contract's shape, for `acme` with every field set (realm `t-acme`, plan 2 R9).
- Modify `platform/gateway/kit-files.txt`: add `common/tenancy/src/test/resources/tenancy/<the tenant schema>`,
  and a header comment line for test resources.
- Modify `scripts/check-skill.sh` `check_platform_gateway`: add the destination case
  `*src/test/resources/*) dest=services/gateway/src/test/resources/${in#*src/test/resources/} ;;`.
- Tests:
  - `tenant/TenantRecordReaderTest`;
  - `tenant/TenantDirectoryTest`;
  - `tenant/TenantRecordContractTest`.

**Interfaces (Produces):**

```java
public enum TenantMode { REALM, ORGANIZATION, API_CLIENT;
    public String wire();                                   // "realm" | "organization" | "api-client"
    public static Optional<TenantMode> fromWire(String s);  // exact, lower case only
}
public enum TenantStatus { PROVISIONING, ACTIVE, SUSPENDED, OFFBOARDING, REMOVED;
    public static Optional<TenantStatus> fromWire(String s); }
public record TenantRecord(String id, Set<TenantMode> modes, Identity identity, List<String> hosts,
        TenantStatus status, OptionalInt requestsPerSecond, Instant updatedAt) {
    public record Identity(String realm, String organizationId, List<String> clientIds) {}
}
public final class TenantRecordReader {
    public static Optional<TenantRecord> read(String key, byte[] value);
    // empty (and the caller counts it) when: not one JSON object; id missing, not a slug, or != key;
    // an unknown mode or status; a host that is not a lower-case DNS name. Unknown fields are ignored.
}
public final class TenantDirectory {
    public void apply(String key, byte[] value);            // null value = tombstone: the tenant is forgotten
    public void markCaughtUp();
    public boolean caughtUp();
    public Optional<TenantRecord> bySlug(String slug);
    public Optional<TenantRecord> byRealm(String realm);
    public Optional<TenantRecord> byOrganization(String organizationId);
    public Optional<TenantRecord> byClient(String clientId);
    public Optional<TenantRecord> byHost(String hostName);  // host name only, case-insensitive, no port
    public boolean knownRealm(String realm);                // any status but REMOVED
    public int size();
}
```

- **Directory shape:** one immutable snapshot (the records plus four indexes) behind an
  `AtomicReference`, replaced whole on every `apply`. Readers never lock.
- **Ruling R17:** a realm, organization id, client id or host claimed by two records is in no
  index; every lookup through it is empty. Each conflict is logged once at ERROR (names the
  identity kind and the two slugs, never anything else) and counted in
  `gateway.tenant.conflicts`. When one of the two records changes or goes, the other resolves
  again.
- **Ruling R20:** hosts match on the host name only, compared without regard to case, never on
  the port.
- A record with status `REMOVED` stays in `bySlug`, so the resolver can tell "removed" from
  "unknown", but it is in no other index.
- Invalid values are counted in `gateway.tenant.records.invalid` and leave the previous record in
  place.

- [ ] **Step 1: Write the failing tests.**
  - `TenantRecordReaderTest`:
    - `readsTheContractShape`, on `tenant-record-example.json`;
    - `keyMustEqualId`;
    - `slugPattern`: `a`, `1acme`, `Acme` and a 32-character slug are refused; `ab` and
      `acme-health` are read;
    - `unknownStatusRefused`, `unknownModeRefused`;
    - `unknownFieldsIgnored`;
    - `missingLimitsIsEmpty`.
  - `TenantDirectoryTest`:
    - `indexesEveryIdentity`;
    - `tombstoneForgets`;
    - `laterRecordReplacesEarlier`;
    - `identityClaimedTwiceResolvesToNobody` (Review Focus 1): `acme` and `beta` both list realm
      `shared-x`, so `byRealm("shared-x")` is empty, and it resolves to `beta` again after `acme`
      drops it;
    - `hostMatchIgnoresCase`: `byHost("ACME.localhost")` finds `acme`;
    - `removedIsOnlyBySlug`;
    - `invalidValueKeepsPrevious`;
    - `knownRealmExcludesRemoved`.
  - `TenantRecordContractTest`:
    - `everySchemaStatusIsKnown` and `everySchemaModeIsKnown`: they read `properties.status.enum`
      and `properties.modes.items.enum` from the copied schema and assert set equality with the
      enums' `wire()` values;
    - `exampleHasEverySchemaRequiredField`.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*Tenant*'`. Expected: FAIL (compile).
- [ ] **Step 3:** Implement. Copy the schema (do not retype it). Add the `kit-files.txt` line and
  the `check-skill.sh` case.
- [ ] **Step 4:** Run the same command. Expected: `ok   gateway --tests *Tenant* (…)`. Then change
  one byte in the copied schema and run `bash scripts/check-skill.sh platform_gateway`. Expected:
  `FAIL platform: kit drift in …schema.json`. Revert it.
- [ ] **Step 5:** Commit `feat(gateway): tenant records and an in-memory directory that refuses a doubly claimed identity`.

### Task 3: The tenant feed, readiness and the opt-in switch

**Files:**
- Create in `tenant/`:
  - `TenancyProperties.java`;
  - `TenantFeed.java`;
  - `TenantRegistryHealthIndicator.java`;
  - `TenancyConfig.java`;
  - `TenancyStartupCheck.java`.
- Modify `application.properties`:
  - `elioo.tenancy.enabled=${ELIOO_TENANCY_ENABLED:false}`;
  - `elioo.gateway.tenancy.topic=${TENANT_TOPIC:platform.tenant.v1}`;
  - `elioo.gateway.tenancy.bootstrap-servers=${KAFKA_BOOTSTRAP_SERVERS:}`;
  - `elioo.gateway.tenancy.sign-in.tenant-code-page=${TENANT_CODE_PAGE:false}`;
  - `management.endpoint.health.group.readiness.include=readinessState,tenantRegistry`;
  - `management.endpoint.health.validate-group-membership=false`.
- Test support: `src/integrationTest/java/com/elioo/gateway/integration/tenant/AbstractTenancyIntegrationTest.java`
  and `src/integrationTest/resources/application-it-tenancy.yml`.
- Tests:
  - `tenant/TenancyPropertiesTest`;
  - `integration/tenant/TenantFeedIntegrationTest` (Testcontainers Kafka, as `ActivityIntegrationTest`
    starts it);
  - `integration/tenant/TenancyOffIntegrationTest`.

**Interfaces (Produces):**

```java
@ConfigurationProperties("elioo.gateway.tenancy") @Validated
public record TenancyProperties(@DefaultValue("platform.tenant.v1") String topic, String bootstrapServers,
        @DefaultValue Map<String, String> kafka,        // extra consumer settings (SASL); fixed ones win
        @DefaultValue("true") boolean feedEnabled,      // false only in integration tests that load the directory by hand
        List<RouteGroup> groups,                        // Task 4
        @DefaultValue SignIn signIn) {
    public record SignIn(@DefaultValue("false") boolean tenantCodePage) {}
}
public final class TenantFeed implements SmartLifecycle {
    public TenantFeed(TenancyProperties properties, TenantDirectory directory, MeterRegistry meters);
    // one daemon thread "elioo-tenant-feed"; KafkaConsumer<String, byte[]>
}
@Component("tenantRegistry") public class TenantRegistryHealthIndicator implements HealthIndicator { … }
// UP with details {tenants: n} once directory.caughtUp(); OUT_OF_SERVICE before
```

- **Ruling R1:**
  - The gateway uses the contract's switch, `elioo.tenancy.enabled`. `TenancyConfig` and every
    tenancy bean are `@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "true")`.
  - `TenancyStartupCheck` is always present. It refuses to start, with a message naming the
    setting, when:
    - `elioo.gateway.tenancy.groups` is non-empty and tenancy is off ("groups configured but
      elioo.tenancy.enabled is false");
    - tenancy is on and there are no groups;
    - tenancy is on and `bootstrap-servers` is blank while `feed-enabled` is true.
- **Ruling R2:** tenancy needs the Keycloak provider. With `elioo.gateway.auth.provider=firebase`
  and tenancy on, the startup check refuses: "tenancy needs the keycloak provider".
- **Ruling R15:**
  - The readiness group always lists `tenantRegistry`, with group-membership validation off, so
    the same `application.properties` serves both modes. With tenancy off the indicator does not
    exist, and readiness is today's.
  - The comment beside the two lines says why validation is off.
- **Ruling R16:** the feed works as follows.
  - **Consumer settings:** no consumer group, `enable.auto.commit=false`,
    `auto.offset.reset=earliest`, `isolation.level=read_committed`,
    `client.id=gateway-tenant-feed`.
  - **Start:**
    1. `partitionsFor(topic)`.
    2. `assign` all of them, `seekToBeginning`.
    3. Snapshot `endOffsets`.
    4. Caught up when every partition's `position` is at least its snapshot.
    5. Then `markCaughtUp()`. An empty topic is caught up at once.
  - **Retries:** while the topic or the broker is missing, retry every 1 s, log one WARN at the
    first failure, and stay not ready.
  - **After catch-up**, a poll failure keeps the copy and the readiness, logs one WARN at the start
    of the outage and one INFO at its end, and keeps retrying.
  - **Metrics:** gauges `gateway.tenant.records` (directory size) and `gateway.tenant.feed.lag`
    (sum of end offset minus position, updated each poll).
  - **Stop:** `wakeup()`, join at most 5 s, close.
- **Kafka ACL:** the Strimzi `gateway` user gains `Read, Describe` on `platform.tenant.v1`
  (Task 11).

`AbstractTenancyIntegrationTest extends AbstractGatewayIntegrationTest`:
- `@ActiveProfiles("it-tenancy")` (added to `it`);
- `application-it-tenancy.yml` sets `elioo.tenancy.enabled=true`,
  `elioo.gateway.tenancy.feed-enabled=false` and the groups of Task 4;
- helpers `void tenant(String json)` (applies a record to the autowired `TenantDirectory` and marks
  it caught up) and `void forget(String slug)`.

- [ ] **Step 1: Write the failing tests.**
  - `TenancyPropertiesTest`:
    - `groupsWithTenancyOffRefuseToStart`;
    - `tenancyWithoutGroupsRefusesToStart`;
    - `firebaseWithTenancyRefusesToStart`;
    - `tenancyOffNeedsNothing`.

    Each uses `ApplicationContextRunner` with the startup check.
  - `TenantFeedIntegrationTest`:
    - `notReadyUntilCaughtUp`: 3 records published before start; readiness is
      `OUT_OF_SERVICE` until all 3 are in the directory, then `UP` with `tenants: 3`;
    - `emptyTopicIsCaughtUpAtOnce`;
    - `laterRecordsArrive`: a record published after catch-up is in the directory within 5 s;
    - `tombstoneRemoves`;
    - `kafkaDownAtStartStaysNotReady` (Review Focus 5): with a bootstrap address nothing listens
      on, readiness stays `OUT_OF_SERVICE` for 10 s, and a tenant route request in that time is
      503 `TENANT_NOT_READY` (Task 7's gate; mark it `@Disabled("Task 7")` until then);
    - `kafkaDownAfterCatchUpKeepsServing`: pause the Kafka container after catch-up; readiness
      stays `UP` and `bySlug("acme")` still answers;
    - `noConsumerGroupIsCreated`: `AdminClient.listConsumerGroups()` shows none for the gateway.
  - `TenancyOffIntegrationTest` (plain `it` profile):
    - `noTenancyBeans`: the context has no `TenantDirectory`, `TenantFeed` or `TenantGate`;
    - `readinessIsTodays`: readiness is `UP` with only `readinessState`;
    - `xTenantHeaderPassesAsToday`: tenancy off strips nothing new, so WireMock receives
      `X-Tenant`.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TenantFeed*' --tests '*TenancyProperties*' --tests '*TenancyOff*'`.
  Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command, then `bash scripts/build-gateway.sh`. Expected: ok, and
  the full build counts the baseline plus this task's tests.
- [ ] **Step 5:** Commit `feat(gateway): tenant feed from platform.tenant.v1, tenantRegistry readiness, opt-in switch`.

### Task 4: Route groups, hosts and tenant header stripping

**Files:**
- Create in `tenant/`:
  - `RouteGroup.java`, `RouteGroups.java`;
  - `TenantRouteFilter.java`: a `WebFilter` at `HIGHEST_PRECEDENCE + 12`;
  - `TenantHeaderFilter.java`: a `WebFilter` at `HIGHEST_PRECEDENCE + 11`;
  - `TenantHeaders.java`.
- Modify `edge/GatewayAttributes.java`: add `ROUTE_GROUP = "elioo.routeGroup"`,
  `HOST_TENANT = "elioo.hostTenant"`, `TENANT = "elioo.tenant"` and
  `SUBJECT_REFS = "elioo.subjectRefs"`.
- Tests:
  - `tenant/RouteGroupsTest`;
  - `tenant/TenantHeaderFilterTest`;
  - `integration/tenant/RouteGroupIntegrationTest`.

**Interfaces (Produces):**

```java
public record RouteGroup(@NotBlank String name, TenantMode mode, boolean platform, boolean tenantHosts,
        List<String> hosts, @NotEmpty List<String> paths) {
    // name lower-kebab, unique; exactly one of mode or platform=true; tenantHosts or at least one host ("*" = any host);
    // each path a PathPattern starting "/api/"
    // platform=true: a platform route group (plan 1 R4): no tenant is resolved or bound, and the tenant rate layer is skipped
    public boolean matches(String hostName, boolean isTenantHost, String rawPath);
}
public final class RouteGroups {
    public RouteGroups(List<RouteGroup> groups, URI publicBaseUrl);
    public Optional<RouteGroup> match(String hostName, boolean isTenantHost, String rawPath); // first match, in configured order
    public boolean knownHost(String hostName, boolean isTenantHost); // a tenant host, a group's host, or the base URL's host
    public boolean anyMode(TenantMode mode);
}
public final class TenantHeaders {
    public static final String SUBJECT_REF = "X-Subject-Ref";
    public static final Pattern SUBJECT_REF_VALUE = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    public static final List<String> STRIPPED = List.of("X-Tenant", "X-Tenant-Id", "Tenant-Id", "tenantId",
            "X-Tenant-Code", "X-Organization", "X-Organization-Id", "X-Org-Id", SUBJECT_REF);
}
```

- **Ruling R3:** a group is `{name, mode | platform, tenant-hosts, hosts, paths}`.
  - A request belongs to the first group, in configured order, whose host side and path side both
    match. The host side holds when `tenant-hosts` is true and the host is a tenant's host, or when
    `hosts` names the host name (case-insensitive) or `*`.
  - **Platform groups** (`platform: true`, no `mode`) carry the services' platform routes (plan 1's
    `elioo.tenancy.platform-routes`), such as plan 4's `/api/*/analytics/analytics-admin/**`. The token check
    runs as on any route; the gate admits with no tenant (Task 7). List them before the tenant groups whose
    paths overlap, since the first match wins.
  - **With tenancy on, `TenantRouteFilter`:**
    1. does nothing on the auth host;
    2. puts `HOST_TENANT` when `directory.byHost(hostName)` finds a tenant;
    3. removes `ROUTE_TARGET` when the host is not a known host, so the request ends 404 like an
       unknown path, with no token check;
    4. on a non-public target, puts `ROUTE_GROUP`, or removes `ROUTE_TARGET` when no group matches,
       which is again 404.

    Public targets need no group.
- **Ruling R11:** with tenancy on, `TenantHeaderFilter` removes every name in
  `TenantHeaders.STRIPPED`, compared without regard to case, from every request on both hosts.
  - It keeps the values of `X-Subject-Ref` in the attribute `SUBJECT_REFS` as a `List<String>`
    (empty when absent), for Task 7 to judge.
  - `baggage` (with any `tenantId`) is already removed by `HeaderHygieneFilter`.
- The demo's and the integration tests' groups (the shape both use):

  ```yaml
  elioo.gateway.tenancy.groups:
    - { name: staff,   mode: realm,        tenant-hosts: true,              paths: ["/api/**"] }
    - { name: members, mode: organization, hosts: ["app.localhost"],       paths: ["/api/**"] }
    - { name: partner, mode: api-client,   hosts: ["api.localhost"],       paths: ["/api/*/appointment/doctor/**"] }
  ```

  The integration tests use the hosts `app.it.example` and `api.it.example`.

- [ ] **Step 1: Write the failing tests.**
  - `RouteGroupsTest`:
    - `firstMatchWins`;
    - `tenantHostsMatchOnlyTenantHosts`;
    - `starMatchesAnyHost`;
    - `pathPatternMustStartWithApi` (a startup refusal);
    - `duplicateNameRefused`;
    - `knownHostIncludesBaseUrlHost`;
    - `platformGroupHasNoMode` (both `mode` and `platform: true` refused; neither refused).
  - `TenantHeaderFilterTest`:
    - `everyStrippedNameIsRemoved`, in lower and upper case;
    - `subjectRefValuesKeptAsAttribute`: two values give a list of two;
    - `noSubjectRefGivesEmptyList`.
  - `RouteGroupIntegrationTest` (`AbstractTenancyIntegrationTest`, tenant `acme` with host
    `acme.it.example`):
    - `unknownHostIs404WithoutIntrospection` (Review Focus 4): Host `evil.it.example` with a valid
      bearer gives an `HTTP_404` envelope, zero introspection calls and zero upstream calls;
    - `hostMatchIgnoresCaseAndPort` (Review Focus 4): `ACME.it.example:8443` resolves `acme`, which
      the test reads through a test-only `GlobalFilter` that copies `HOST_TENANT` into a response
      header;
    - `routeInNoGroupIs404`: with only the `partner` group on `api.it.example`,
      `/api/v1/appointment/patient/me` there is 404;
    - `publicRouteNeedsNoGroup`;
    - `authHostUntouched`: an auth-host allowlisted path still reaches Keycloak's WireMock.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*RouteGroup*' --tests '*TenantHeader*'`.
  Expected: FAIL.
- [ ] **Step 3:** Implement. Bind `groups` into `TenancyProperties` (Task 3). Both filters are
  beans of `TenancyConfig`, so they are absent with tenancy off.
- [ ] **Step 4:** Run the same command. Expected: ok.
- [ ] **Step 5:** Commit `feat(gateway): route groups per mode, host resolution, tenant headers stripped`.

### Task 5: Token claims, the realm-routing token check and the auth host's realms

**Files:**
- Create `auth/TokenClaims.java`.
- Modify `auth/TokenVerdict.java`: `Active` gains its claims.
- Modify `auth/keycloak/Rfc7662TokenCheck.java`: a constructor with `boolean readTenantClaims`.
- Modify `auth/keycloak/KeycloakEndpoints.java`: `forRealm`.
- Create `auth/keycloak/KnownRealms.java` and `auth/keycloak/RealmTokenCheck.java`.
- Modify `auth/keycloak/KeycloakAuthConfig.java`: `providerTokenCheck` is
  `@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "false", matchIfMissing = true)`.
  `TenancyConfig` defines the tenancy one under the same bean name, `providerTokenCheck`.
- Modify `route/AuthHostAllowlist.java` and `route/RouteTable.java`: realms from `KnownRealms`.
- Modify `limit/IpRateLimitFilter.java`: a credential submission is any accepted auth-host path
  matching `^/realms/[^/]+/login-actions/`.
- Modify `src/testSupport/java/com/elioo/gateway/support/FakeKeycloak.java`:
  - a realm-aware constructor;
  - `introspectPath()` and `certsPath()`;
  - `signAccessToken(String sub, Map<String, Object> claims)`;
  - `stubIntrospection(String token, Map<String, Object> answer)`.

  The existing constants and methods are unchanged.
- Tests:
  - `auth/TokenClaimsTest`;
  - `auth/keycloak/RealmTokenCheckTest`;
  - `auth/keycloak/KeycloakEndpointsTest` (a new case);
  - `route/AuthHostAllowlistTest` (new cases);
  - `auth/keycloak/Rfc7662TokenCheckTest` (new cases).

**Interfaces (Produces):**

```java
public record TokenClaims(String issuer, String clientId, String tenantId, String tenantMode, Set<String> organizations) {
    public static final TokenClaims NONE = new TokenClaims(null, null, null, null, Set.of());
    public static TokenClaims fromIntrospection(Map<String, Object> answer);
    // issuer = "iss"; clientId = "client_id", else "azp"; tenantId = "tenant_id"; tenantMode = "tenant_mode";
    // organizations from "organization": a JSON object -> each value's "id" (a value without one is skipped);
    // a JSON array -> its strings; anything else -> empty. Non-string values elsewhere -> null.
}
public sealed interface TokenVerdict {
    record Active(String sub, TokenClaims claims) implements TokenVerdict {
        public Active(String sub) { this(sub, TokenClaims.NONE); }
    }
    … Inactive, Unavailable unchanged
}
public Rfc7662TokenCheck(WebClient client, KeycloakEndpoints endpoints, String clientId, String clientSecret,
        LocalJwtPreCheck preCheck, boolean readTenantClaims);   // the 5-argument constructor passes false
public KeycloakEndpoints forRealm(String realm);   // same hosts and internal URL; publicIssuer's "/realms/<x>" replaced by "/realms/<realm>"
@FunctionalInterface public interface KnownRealms {
    boolean contains(String realm);
    static KnownRealms only(String realm) { return realm::equals; }
}
public final class RealmTokenCheck implements TokenCheck {
    public RealmTokenCheck(KeycloakEndpoints shared, KnownRealms realms, Function<String, TokenCheck> perRealm);
}
public static boolean allowed(String rawPath, KnownRealms realms);   // AuthHostAllowlist; allowed(path, realm) delegates with only(realm)
public RouteTable(GatewayProperties gateway, Optional<KeycloakEndpoints> keycloak, KnownRealms realms); // the 2-arg constructor stays, with only(realm)
```

- **Ruling R4:**
  - Every tenant claim the gateway judges comes from the introspection answer, never from the
    token's own payload.
  - `RealmTokenCheck` reads the JWT payload's `iss` without verifying it, only to choose the realm
    to ask.
  - The introspection answer's `iss` must equal it; otherwise the verdict is `Inactive("issuer")`.
- **Ruling R5:**
  - The issuer allowlist is the configured (shared) realm plus every realm in the directory whose
    tenant is not `removed`. All of them are on the configured Keycloak, with the same public base:
    a tenant realm's issuer is `shared.forRealm(realm).publicIssuer()`, exactly.
  - Anything else gives `Inactive("issuer")` with no introspection call. That covers an
    unparsable payload (`Inactive("malformed")`), an `iss` on another host, a realm with a slash,
    and an unknown or removed realm.
  - `perRealm` gives the realm's `Rfc7662TokenCheck`, with `readTenantClaims=true`, built with
    `KeycloakAuthConfig.preCheck(shared.forRealm(realm), introspectionClient)`. It shares the one
    `elioo-auth-server` pool, and is cached in a `ConcurrentHashMap` by realm. The cache is
    consulted only after `KnownRealms` said yes.
  - `GuardedTokenCheck` (one `auth-server` breaker) wraps it, as today.
- **Ruling R6:**
  - The gateway introspects against every realm as the same client, `GATEWAY_CLIENT_ID`, with the
    same secret, `GATEWAY_CLIENT_SECRET`.
  - Plan 2's provisioning creates that client in each tenant realm with that secret. There are no
    per-realm gateway secrets, so a new tenant needs no gateway restart.
- **Tenancy-on `KnownRealms` bean:** `realm -> realm.equals(shared.realm()) || directory.knownRealm(realm)`.
  The auth host's allowlist and the sign-in rate limit layer therefore serve tenant realms too.

- [ ] **Step 1: Write the failing tests.**
  - `TokenClaimsTest`:
    - `readsTenantClaims`;
    - `clientIdFallsBackToAzp`;
    - `organizationObjectGivesIds`: `{"beta":{"id":"0f1e…"}}` gives `{"0f1e…"}`;
    - `organizationArrayGivesStrings`;
    - `organizationOtherShapeIsEmpty`;
    - `nonStringTenantIdIsNull`.
  - `Rfc7662TokenCheckTest`:
    - `claimsReadWhenAsked`;
    - `claimsNoneByDefault`: the existing `activeWithSub` test still gets `new Active("u1")`.
  - `KeycloakEndpointsTest.forRealmKeepsHostsAndChangesRealm`: with
    `https://auth.example/realms/demo` and realm `t-acme`, the issuer is
    `https://auth.example/realms/t-acme` and the introspection URI is
    `http://keycloak:8080/realms/t-acme/protocol/openid-connect/token/introspect`.
  - `AuthHostAllowlistTest`:
    - `knownTenantRealmAllowed`;
    - `unknownRealmRefused`;
    - `realmWithEncodedSlashRefused`;
    - the existing cases unchanged.
  - `RealmTokenCheckTest` (WireMock, two realms `demo` and `t-acme`):
    - `introspectsAgainstTheIssuersRealm`: a `t-acme` token calls only `/realms/t-acme/…/introspect`;
    - `unknownRealmIsInactiveWithoutCall`;
    - `removedRealmIsRefusedWithoutIntrospection` (Review Focus 2): `acme` (realm `t-acme`) is in the
      directory as `removed`, so the verdict is `Inactive("issuer")` and there are zero calls;
    - `otherHostIssuerRefused`;
    - `garbageTokenIsMalformed`;
    - `answerIssuerMustMatch`: the answer says `iss` = `demo` for a `t-acme` token, so
      `Inactive("issuer")`;
    - `noCacheTwoChecksTwoCalls`.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TokenClaims*' --tests '*RealmTokenCheck*' --tests '*Rfc7662*' --tests '*KeycloakEndpoints*' --tests '*AuthHostAllowlist*'`.
  Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command, then `bash scripts/build-gateway.sh`. Expected: ok, with
  every existing test green.
- [ ] **Step 5:** Commit `feat(gateway): tenant claims from introspection, token check routed by realm, auth host serves tenant realms`.

### Task 6: The tenant resolver

**Files:**
- Create in `tenant/`: `TenantDecision.java`, `TenantResolver.java`, and `TenantGate.java` with
  only its nested types `GateAnswer` and `Admit` (Task 7 adds the rest).
- Test: `tenant/TenantResolverTest`.

**Interfaces (Produces):**

```java
public sealed interface TenantDecision {
    record Pass(TenantRecord tenant, boolean clientToken) implements TenantDecision {}
    record Refuse(ErrorCode code, Duration retryAfter, String reason)
            implements TenantDecision, TenantGate.GateAnswer {}   // retryAfter null when none; reason a fixed word
}
// Task 6 also creates the empty shell of TenantGate (the GateAnswer and Admit types); Task 7 adds decide() and OFF.
public final class TenantResolver {
    public TenantResolver(TenantDirectory directory, String sharedRealm, KeycloakEndpoints shared);
    public TenantDecision resolve(RouteGroup group, TokenClaims claims, Optional<TenantRecord> hostTenant);
}
```

**Ruling R7, the order.** The first rule that applies decides. Each refusal is counted in
`gateway.tenant.refused{reason}`.

| # | Condition | Answer | `reason` |
|---|---|---|---|
| 1 | `!directory.caughtUp()` | 503 `TENANT_NOT_READY`, `Retry-After: 5` | `not-ready` |
| 2 | `tenant_mode` absent or not one of the three | 401 `AUTH_REQUIRED` | `no-mode` |
| 3 | `tenant_id` absent or not a slug | 401 `AUTH_REQUIRED` | `no-tenant` |
| 4 | find the tenant **by the token's own mode**, below; none | 401 `AUTH_REQUIRED` | `unknown-tenant` |
| 5 | found tenant's `id` ≠ `tenant_id` | 401 `AUTH_REQUIRED` | `tenant-mismatch` |
| 6 | status `removed` | 401 `AUTH_REQUIRED` | `removed` |
| 7 | status `provisioning` | 503 `TENANT_NOT_READY`, `Retry-After: 5` | `provisioning` |
| 8 | status `suspended` or `offboarding` | 403 `TENANT_SUSPENDED` | `suspended` |
| 9 | `hostTenant` present and ≠ found tenant | 401 `AUTH_REQUIRED` | `host-mismatch` |
| 10 | group mode ≠ the token's mode, or not in the tenant's `modes` | 403 `TENANT_MODE_MISMATCH` | `mode` |
| — | otherwise | `Pass(tenant, clientToken = tokenMode == API_CLIENT)` | |

Finding the tenant by the token's mode (row 4), with the realm taken from the answer's `iss`:
- **`realm`:** `directory.byRealm(realm)`.
- **`organization`:**
  - the realm must be the shared realm;
  - `organizations` must hold exactly one id (**Ruling R8:** none or several means no active
    organization, so `unknown-tenant`);
  - then `directory.byOrganization(id)`.
- **`api-client`** (**Ruling R9:** a client token is one whose answer says `tenant_mode` =
  `api-client`; its client is `client_id`, else `azp`):
  - if the realm is a tenant realm: that realm's tenant, and its `identity.clientIds` must contain
    the client;
  - if it is the shared realm: `directory.byClient(client)`.

Why the order is this:
- **"Not yet arrived"** at the gateway is a tenant the copy knows as `provisioning`, or a copy not
  yet caught up (row 1). An identity the copy does not know is 401, as the contract says.
- **Mode comes last**, so a suspended tenant learns it is suspended whatever route it calls. A user
  token on the `partner` group, or a client token on `staff`, is `TENANT_MODE_MISMATCH`, not 401,
  because the tenant itself was found (T§5.2: "the gateway refuses a token on a route group whose
  mode is not one of them").

- [ ] **Step 1: Write the failing tests:** one `@Test` per row, named after its `reason`
  (`notReadyIs503`, `noModeIs401`, …, `modeMismatchIs403`), each asserting `code`, `retryAfter`
  and `reason`. Plus:
  - `realmTenantPasses`;
  - `organizationTenantPasses`;
  - `sharedRealmClientPasses`;
  - `tenantRealmClientPasses`;
  - `tenantRealmClientNotListedIsUnknown`;
  - `twoOrganizationsIsUnknownTenant`;
  - `organizationTokenFromTenantRealmIsUnknown`;
  - `userTokenOnApiClientGroupIsModeMismatch`;
  - `clientTokenOnRealmGroupIsModeMismatch`;
  - `groupModeNotInTenantModesIsModeMismatch`;
  - `suspendedBeatsModeMismatch`;
  - `offboardingIsSuspended`.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TenantResolver*'`. Expected: FAIL.
- [ ] **Step 3:** Implement as the table says. No I/O and no clock.
- [ ] **Step 4:** Run the same command. Expected: ok.
- [ ] **Step 5:** Commit `feat(gateway): tenant resolution per mode, with status, host and mode checks`.

### Task 7: The tenant gate in the token check, `X-Subject-Ref`, and the access line

**Files:**
- Modify `tenant/TenantGate.java` (from Task 6): add `decide` and `OFF`. Create
  `tenant/DirectoryTenantGate.java`.
- Modify `auth/TokenCheckWebFilter.java`: a 4-argument constructor with `TenantGate`. The
  3-argument one passes `TenantGate.OFF`.
- Modify `auth/SecurityChains.java`: the bearer and session chains take
  `ObjectProvider<TenantGate>`, with `getIfAvailable(() -> TenantGate.OFF)`.
- Modify `core/filters/IWebFilter.java` (adapted, not drift-checked): the access line adds
  `kv("tenantId", …)` only when the `TENANT` attribute is set.
- Remove `@Disabled("Task 7")` from `TenantFeedIntegrationTest.kafkaDownAtStartStaysNotReady`.
- Tests:
  - `tenant/DirectoryTenantGateTest`;
  - `auth/TokenCheckWebFilterTest` (new cases);
  - `integration/tenant/TenantGateIntegrationTest`;
  - `integration/tenant/CallerTenantHeaderIntegrationTest`.

**Interfaces (Produces):**

```java
public interface TenantGate {
    TenantGate OFF = (exchange, active) -> Mono.just(Admit.NONE);
    Mono<GateAnswer> decide(ServerWebExchange exchange, TokenVerdict.Active active);
    sealed interface GateAnswer permits Admit, TenantDecision.Refuse {}
    record Admit(TenantRecord tenant, Optional<String> subjectRef) implements GateAnswer {
        public static final Admit NONE = new Admit(null, Optional.empty());
    }
}
public final class DirectoryTenantGate implements TenantGate {
    public DirectoryTenantGate(TenantResolver resolver, MeterRegistry meters);
}
```

(`TenantDecision.Refuse` implements `GateAnswer` from Task 6.)

`DirectoryTenantGate.decide`:
1. No `ROUTE_GROUP` attribute, or a platform group: `Admit.NONE`. The first cannot happen on a
   non-public target with tenancy on (Task 4), and keeps public routes untouched; the second serves
   platform routes with no tenant.
2. Otherwise `resolver.resolve(group, active.claims(), hostTenant)`:
   - `Refuse` is returned as it is;
   - `Pass` goes on to the subject reference.
3. **Ruling R10, the subject reference:**
   - `SUBJECT_REFS` is empty: `Admit(tenant, empty)`.
   - Group mode is `API_CLIENT` and the token is a client token:
     - exactly one value matching `TenantHeaders.SUBJECT_REF_VALUE` gives `Admit(tenant, value)`;
     - otherwise `Refuse(FIELD_INVALID, null, "subject-ref")`, which is 400.
   - Otherwise the reference is dropped: `Admit(tenant, empty)`, counted in
     `gateway.subjectref.dropped`, with no log line.

`TokenCheckWebFilter`, after an `Active` verdict:
- **`Admit`:**
  - `USER_ID` becomes `ref:<value>` when a subject reference is present, else `sub`;
  - `TENANT` is set to the record when one is present;
  - `Authorization` becomes `Bearer <token>`, unchanged;
  - `X-Subject-Ref` is set to the value when present;
  - `contextWrite` puts `MDCKeys.USER_ID` and, with a tenant, `MDCKeys.TENANT_ID`.
- **`Refuse`:** `refusals.refuse(exchange, code)`, or with `retryAfter` when there is one.
  **Ruling R24:** a refusal from the gate never ends the session. The token is live; the tenant is
  refused.
- **Errors:** an error from the gate is 503 `DOWNSTREAM_UNAVAILABLE` with `Retry-After: 10`, as
  for a failing token source.

**Ruling R14:**
- The gateway puts no `tenantId` in `baggage`. It still sends `baggage: userId=<USER_ID>`, which is
  `ref:<id>` for a subject reference; services take the tenant from the token (plan 1).
- `tenantId` is in the access line and the MDC only when a tenant was resolved, so with tenancy
  off the line is unchanged.

- [ ] **Step 1: Write the failing tests.**
  - `DirectoryTenantGateTest`:
    - `publicRouteAdmitsWithoutTenant`;
    - `platformGroupAdmitsWithoutTenant`: a shared-realm token with no `tenant_id` on a platform group
      gives `Admit.NONE`, and `X-Subject-Ref` is dropped;
    - `refusalPassesThrough`;
    - `clientTokenSubjectRefAdmitted`;
    - `subjectRefTwiceIs400` (Review Focus 3);
    - `subjectRefBadCharactersIs400` (a space, 129 characters);
    - `subjectRefWithUserTokenIsDropped` (Review Focus 3), which counts the drop;
    - `subjectRefOnRealmGroupWithClientTokenIsDropped`.
  - `TokenCheckWebFilterTest`:
    - `gateRefusalIs403WithoutEndingSession`: `TokenSource.rejected` is never called;
    - `notReadyHasRetryAfter5`;
    - `admitSetsTenantAndUserRef`;
    - `gateErrorIs503`;
    - every existing case unchanged.
  - `TenantGateIntegrationTest`. The tenants are:
    - `acme`: `realm`, realm `t-acme`, host `acme.it.example`, active;
    - `beta`: `organization`, org id `org-beta`, active;
    - `partner`: `api-client`, client `api-partner`, active;
    - `frozen`: `realm`, realm `t-frozen`, suspended.

    Names follow plan 2 R9: realm `t-<slug>`, API client `api-<slug>`.

    Tokens are made with `FakeKeycloak` per realm and `stubIntrospection`. Tests:
    - `realmTokenOnTenantHostRelayedUnchanged`: the service receives the same `Authorization`, and
      no header beyond today's;
    - `organizationTokenOnSharedHostRelayed`;
    - `clientTokenWithSubjectRefRelaysRef`: the service receives `X-Subject-Ref: dr-001` and
      `baggage: userId=ref%3Adr-001`;
    - `tenantIdMismatchIs401`;
    - `suspendedIs403`, `provisioningIs503WithRetryAfter5`, `removedIs401`;
    - `modeMismatchIs403`: a `beta` user token on `api.it.example` doctor routes;
    - `realmTokenOnOtherTenantsHostIs401`;
    - `accessLineCarriesTenantId`, captured with the logback list appender that
      `AccessLineIntegrationTest` uses.
  - `CallerTenantHeaderIntegrationTest.callerTenantHeaderIsIgnored` (T§5.9). An `acme` token is
    sent on `acme.it.example` with `X-Tenant: beta`, `X-Tenant-Id: beta`, `tenantId: beta`,
    `baggage: tenantId=beta` and `X-Subject-Ref: dr-9`. Assert:
    - 200;
    - WireMock received none of those headers and no `baggage` containing `tenantId`;
    - the access line says `tenantId=acme`.

    Also `subjectRefLowercaseNameIsStillStripped` (Review Focus 3): `x-subject-ref: dr-9` with a
    user token does not reach the service.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TenantGate*' --tests '*CallerTenantHeader*' --tests '*TokenCheckWebFilter*' --tests '*TenantFeed*'`.
  Expected: FAIL.
- [ ] **Step 3:** Implement. `DirectoryTenantGate` and `TenantResolver` are `TenancyConfig` beans.
- [ ] **Step 4:** Run the same command, then `bash scripts/build-gateway.sh`. Expected: ok.
- [ ] **Step 5:** Commit `feat(gateway): tenant gate after the token check; X-Subject-Ref only from api-client tokens; tenant in the access line`.

### Task 8: The per-tenant rate limit layer

**Files:**
- Modify `limit/LimitProperties.java`: add `Rate tenant`, defaulting to `new Rate(100, 200, 1)`.
- Modify `limit/RateLayers.java`: `tenant(Rate rate)`.
- Create `limit/TenantRateLimitFilter.java`, a `GlobalFilter` at order `-60`, a `TenancyConfig`
  bean.
- Modify `application.properties`:
  `elioo.gateway.rate-limits.tenant.replenish-rate=${RATE_LIMIT_TENANT_RPS:100}` and
  `.burst-capacity=${RATE_LIMIT_TENANT_BURST:200}`.
- Test: `integration/limit/TenantRateLimitIntegrationTest`.

**Interfaces (Produces):**

```java
public RateLayer tenant(Rate rate);   // one RedisRateLimiter per distinct Rate, layer name "tenant", as route() does per rate
public static Rate forTenant(TenantRecord tenant, Rate fallback); // in TenantRateLimitFilter: requestsPerSecond n -> Rate(n, 2n, 1)
```

- **Ruling R12:**
  - Layer "tenant" sits between the IP layers (WebFilters, before security) and the user layer
    (order `-50`). It keys on `tenant:<slug>`, and runs only when the `TENANT` attribute is set.
  - **Rate:** the record's `limits.requestsPerSecond` `n` gives replenish `n` and burst `2n`;
    without it, `elioo.gateway.rate-limits.tenant`.
  - **Refused:** 429 `RATE_LIMITED` with `Retry-After`.
  - **Redis:** fails open and is counted, as every layer does (`gateway.ratelimit.failopen{layer=tenant}`).
- The user layer keys on `USER_ID`, which is `ref:<id>` behind a subject reference (Task 7). Each
  opaque doctor therefore has its own user bucket, and the tenant layer bounds the client as a
  whole.

- [ ] **Step 1: Write the failing tests** (`AbstractTenancyIntegrationTest`, `flushRedis()` before
  and after):
  - `tenantLayerRefusesAfterBurst`: `partner` with `requestsPerSecond: 2`; of 8 immediate calls
    from distinct subject references, at least one is 429 `RATE_LIMITED` with `Retry-After: 1`;
  - `otherTenantUnaffected`: `acme` calls in the same second are all 200;
  - `defaultRateWhenRecordHasNone`: with test properties at 1/2, the third immediate call is 429;
  - `runsBeforeUserLayer`: with the user layer at 100 and the tenant layer at 1/1, the second call
    is refused, and `gateway.ratelimit.refused{layer=tenant}` is 1;
  - `noTenantNoLayer`: a public route does not touch the tenant bucket (no
    `request_rate_limiter.{tenant:` key in Redis);
  - `redisDownFailsOpen`.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TenantRateLimit*'`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run the same command and `--tests '*RateLimit*'`. Expected: ok, with the existing
  rate-limit tests unchanged.
- [ ] **Step 5:** Commit `feat(gateway): per-tenant rate limit between the IP and user layers`.

### Task 9: Activity records carry the tenant

**Files:**
- Modify `activity/ActivityRecord.java`: add `String tenantId` as the last component, annotated
  `@JsonInclude(JsonInclude.Include.NON_NULL)`.
- Modify `activity/ActivityRecorder.java`: `tenantId` from the `TENANT` attribute.
- Modify `activity/ActivitySender.java`: the header and the key.
- Create `services/gateway/src/test/resources/activity/activity-record-v1-tenant.json`, and a
  byte-identical `platform/audit/src/test/resources/contract/activity-record-v1-tenant.json`.
  Each is `activity-record-v1.json` plus `"tenantId": "acme"`.
- Modify `scripts/check-skill.sh` `check_platform_gateway`: a second `cmp` line for the
  `-tenant.json` pair.
- Tests:
  - `activity/ActivityRecordContractTest` (new cases);
  - `activity/ActivitySenderTest` (new cases);
  - in `platform/audit`, `ActivityRecordReaderTest.tenantRecordIsAccepted`.

**Ruling R13:**
- `tenantId` is left out of the JSON when null, so with tenancy off a record is byte-for-byte
  today's.
- With a tenant, the record has `"tenantId":"<slug>"`, the Kafka header `tenant-id: <slug>`, and
  the key `<slug>:<userId or clientIp>`. Without one, the header is absent and the key is today's.
- `gateway.activity.v1` stays a platform topic. A record with no tenant (a request refused before
  resolution, a public route) is valid there. The audit service's reader already ignores unknown
  fields; storing `tenantId` is the audit side's work (plan 2's per-tenant audit).

- [ ] **Step 1: Write the failing tests.**
  - `ActivityRecordContractTest`:
    - `recordWithoutTenantMatchesV1` (the existing assertion, unchanged);
    - `recordWithTenantMatchesTenantExample`: the same fields as `activity-record-v1-tenant.json`.
  - `ActivitySenderTest`:
    - `tenantHeaderAndKey`: the `ProducerRecord` has header `tenant-id` = `acme`, and key
      `acme:u1`;
    - `noTenantNoHeader`;
    - `noUserKeyIsTenantAndIp`.
  - `ActivityRecordReaderTest.tenantRecordIsAccepted` (audit): it reads the `-tenant.json` example
    without a refusal.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*Activity*'` and
  `bash scripts/build-audit.sh --tests '*ActivityRecordReader*'`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run both commands and `bash scripts/check-skill.sh platform_gateway`. Expected:
  ok.
- [ ] **Step 5:** Commit `feat(gateway): activity records carry the tenant (field, tenant-id header, key)`.

### Task 10: Web sign-in per realm and the tenant-code page

**Files:**
- Modify `auth/keycloak/KeycloakClientRegistrationConfig.java`:
  - extract `static ClientRegistration registration(String id, KeycloakProperties p, KeycloakEndpoints kc, String redirectUri, Set<String> scopes)`,
    with today's bean building `keycloak` through it (same values);
  - the `clientRegistrations` and `authorizationRequestResolver` beans become
    `@ConditionalOnProperty(name = "elioo.tenancy.enabled", havingValue = "false", matchIfMissing = true)`.
- Create in `tenant/`:
  - `TenantClientRegistrations.java`;
  - `TenantAuthorizationRequestResolver.java`;
  - `TenantCodePage.java` (a `RouterFunction`, only with `sign-in.tenant-code-page=true`).
- Modify `auth/SecurityChains.java`: the post-logout redirect comes from a template with tenancy
  on.
- Modify `auth/keycloak/SessionTokenSource.java`: an absent registration gives "no token".
- Modify `tenant/TenantRouteFilter.java`: refuse sign-in start on a tenant host whose tenant is not
  active.
- Test: `integration/tenant/TenantSignInIntegrationTest`.

**Interfaces (Produces):**

```java
public final class TenantClientRegistrations implements ReactiveClientRegistrationRepository {
    public TenantClientRegistrations(KeycloakProperties p, KeycloakEndpoints shared, TenantDirectory directory, RouteGroups groups);
    // "keycloak"      -> the shared realm, today's redirect URI; scopes openid, plus "organization" when groups.anyMode(ORGANIZATION)
    // "tenant-<slug>" -> the tenant's realm (shared.forRealm(identity.realm)), when the tenant has REALM and is not REMOVED;
    //                    redirect "<scheme>://{baseHost}{basePort}/login/oauth2/code/{registrationId}"; scopes openid
    // anything else   -> empty
}
public final class TenantAuthorizationRequestResolver implements ServerOAuth2AuthorizationRequestResolver {
    public TenantAuthorizationRequestResolver(ReactiveClientRegistrationRepository registrations, boolean tenantCodePage);
    // wraps DefaultServerOAuth2AuthorizationRequestResolver with PKCE (S256), as today
}
public final class TenantCodePage { @Bean RouterFunction<ServerResponse> tenantCodePage(TenantDirectory directory); }
```

**Ruling R18:**
- **The tenant from the host:** `GET /oauth2/authorization/keycloak` on a host whose
  `HOST_TENANT` has mode `realm` resolves with `tenant-<slug>`. On any other host it resolves with
  `keycloak` (the shared realm; in organization mode Keycloak then asks which organization).
- **Explicit ids:** `/oauth2/authorization/tenant-<slug>` asked directly resolves only when
  `HOST_TENANT` is that tenant, or when the tenant-code page is on and the host is no tenant's.
  Otherwise the resolver returns empty, which is 404.
- **Redirect URI:**
  - `<scheme>` is the scheme of `GATEWAY_BASE_URL`, since TLS ends at the ingress;
  - `{baseHost}{basePort}` come from the request's `Host`, which Task 4 has already proved to be a
    known host;
  - plan 2 registers `<scheme>://<host>/login/oauth2/code/tenant-<slug>` for each of the tenant's
    hosts on the realm's gateway client.
- **Post-logout redirect:** with tenancy on it is `<scheme>://{baseHost}{basePort}/`, and the
  fallback logout-success URL is `/`. Plan 2 registers `<scheme>://<host>/` as a post-logout URI.
- **Sign-in start on a tenant host whose tenant is not active** is refused by `TenantRouteFilter`:
  - `provisioning`: 503 `TENANT_NOT_READY`, `Retry-After: 5`;
  - `suspended` or `offboarding`: 403 `TENANT_SUSPENDED`;
  - `removed`: 404.
- **Ruling R23:** a session whose registration is gone (the tenant was removed) has no token, so
  401 `AUTH_REQUIRED`. Refresh and logout keep working for a suspended tenant, because its
  registration still resolves.

**Ruling R19, the tenant-code page** (off by default, for systems without subdomains):
- `GET /sign-in` on a host that is not a tenant's answers 200 `text/html; charset=utf-8` with
  `Cache-Control: no-store`. The body is exactly:

  ```html
  <!doctype html><html lang="en"><head><meta charset="utf-8"><title>Sign in</title></head><body><form method="get" action="/sign-in"><label for="tenant">Tenant code</label><input id="tenant" name="tenant" required pattern="[a-z][a-z0-9-]{1,30}" autocomplete="organization"><button type="submit">Continue</button></form></body></html>
  ```

- `GET /sign-in?tenant=<code>`:
  - a slug naming an `active` tenant with mode `realm` gives 302 to
    `/oauth2/authorization/tenant-<code>`;
  - anything else gives the same page with `<p role="alert">Unknown tenant code.</p>` before the
    form, 200, whatever the reason. Unknown, suspended and removed codes look alike, so the page
    cannot be used to find tenants.
- The tenant code is the slug.

- [ ] **Step 1: Write the failing tests** (`TenantSignInIntegrationTest`, with `FakeKeycloak` for
  realms `demo`, `t-acme` and `t-hosp` (plan 2 R9), and the `signIn()` helper of `WebSignInIntegrationTest`
  generalised to a host):
  - `tenantHostSignsInToItsRealm`: on `acme.it.example`, `Location` starts with
    `https://auth.it.example/realms/t-acme/protocol/openid-connect/auth` and its `redirect_uri` is
    `https://acme.it.example/login/oauth2/code/tenant-acme`;
  - `otherTenantHostOtherRealm`: `hosp.it.example` goes to `/realms/t-hosp/`;
  - `sharedHostAsksForOrganization`: on `app.it.example`, `/realms/demo/` with
    `scope=openid organization`;
  - `noOrganizationScopeWithoutOrganizationGroup`;
  - `callbackOnTenantHostCreatesSession`, then `GET /api/v1/appointment/patient/me` with the
    cookie is relayed with the acme token;
  - `explicitOtherTenantRegistrationIs404`: `/oauth2/authorization/tenant-hosp` on
    `acme.it.example` is 404;
  - `suspendedTenantSignInIs403`;
  - `provisioningTenantSignInIs503`;
  - `suspendedTenantSessionGets403NotSignOut`: a live session, then the tenant suspended; the API
    call is 403 `TENANT_SUSPENDED`, and the session key is still in Redis;
  - `removedTenantSessionIs401`;
  - `logoutReturnsToTheTenantHost`: `post_logout_redirect_uri=https://acme.it.example/`;
  - `tenantCodePageOffIs404`;
  - with the page on (a nested class with its own property):
    - `tenantCodePageServesForm`, with the exact body;
    - `knownCodeRedirects`;
    - `unknownAndSuspendedCodesLookAlike`: identical status and body;
    - `explicitRegistrationAllowedOnSharedHostWithPage`.
  - `tenancyOffSignInUnchanged`: the plain `it` profile; `WebSignInIntegrationTest` passes
    unchanged (run it in Step 4).
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --tests '*TenantSignIn*'`. Expected: FAIL.
- [ ] **Step 3:** Implement. Check that Spring Security 7's
  `OidcClientInitiatedServerLogoutSuccessHandler` expands `{baseHost}` and `{basePort}` in the
  post-logout URI. If it does not, expand them in a small wrapper; `logoutReturnsToTheTenantHost`
  is the judge.
- [ ] **Step 4:** Run the same command, `--tests '*WebSignIn*' --tests '*Refresh*'`, then
  `bash scripts/build-gateway.sh`. Expected: ok, with the baseline tests all green.
- [ ] **Step 5:** Commit `feat(gateway): web sign-in to the host's realm, organization choice on the shared host, optional tenant-code page`.

### Task 11: Delivery: manifests, Kafka ACL, README

**Files:**
- Modify `platform/gateway/k8s/configmap.yaml`: a commented example of `elioo.tenancy.enabled` and
  `elioo.gateway.tenancy.groups` (the three-group shape of Task 4, with `app.example`,
  `api.example` and `tenant-hosts: true`).
- Modify `platform/gateway/k8s/deployment.yaml`: env `ELIOO_TENANCY_ENABLED: "false"` with a
  comment, and `TENANT_TOPIC`.
- Modify `platform/kafka/strimzi/users/gateway.yaml`: add the ACL
  `{topic platform.tenant.v1, literal, [Read, Describe]}`, and update the header comment
  ("consumes platform.tenant.v1 without a group"). **Ruling R26:** the gateway gets nothing on the other
  three platform topics: it neither migrates nor exports, and least privilege holds.
- Modify `platform/kafka/strimzi/users/appointment.yaml` and `reporting.yaml` (the demo services, plan 2 I9,
  plan 1 Task 17): Read and Describe on `platform.tenant.v1` (no group) and on `platform.tenant-command.v1`
  with group `<service>-tenant-commands`; Write and Describe on `platform.tenant-migration.v1` and
  `platform.tenant-command-result.v1`. The topic manifests themselves are plan 2's.
- Modify `platform/gateway/README.md`: a new section `## Tenancy`. It covers:
  - the switch and that it is opt-in;
  - route groups (shape, order, host side, 404 rules);
  - how each mode finds the tenant (Task 6's table);
  - the refusals;
  - readiness and the feed;
  - the header rules (stripped list, `X-Subject-Ref`);
  - the per-tenant rate layer (the layers now number five, in order:
    `ip`, `signin`, `tenant`, `user`, `route`);
  - web sign-in per realm, and the tenant-code page;
  - what plan 2's provisioning must give the gateway: the gateway client in each realm with the
    shared secret, redirect and post-logout URIs per host, introspection claims;
  - the activity `tenantId`;
  - the settings table (`ELIOO_TENANCY_ENABLED`, `TENANT_TOPIC`, `TENANT_CODE_PAGE`,
    `RATE_LIMIT_TENANT_RPS`, `RATE_LIMIT_TENANT_BURST`).
- Test: `ShippedConfigMapTest` gains `tenancyExampleIsCommentedOut`: the shipped YAML parses, and
  binds with tenancy off.

- [ ] **Step 1:** Add the test. Run `bash scripts/build-gateway.sh --tests '*ShippedConfigMap*'`.
  Expected: FAIL.
- [ ] **Step 2:** Write the files. Run `bash platform/kafka/check-manifests.sh` (from
  `skills/elioo-java-style/`). Expected: its ok line.
- [ ] **Step 3:** Run `bash scripts/build-gateway.sh`. Expected:
  `ok   gateway image (uid=10001), 5 manifests` and `ok   gateway build (<baseline + new> tests)`,
  with none skipped. Run `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 4:** Commit `feat(gateway): tenancy in the manifests, the Kafka ACL and the README`.

### Task 12: The reactive demo on the tenancy layer

**Files** (under `demo/`):
- `services/appointment/` and `services/reporting/`:
  - the kit's tenancy layer, rendered with each service's root (`com.elioo.appointment`,
    `com.elioo.reporting`). Take exactly the file set `bash scripts/build-sample.sh --tenancy`
    adds to a plain render: diff the two renders' trees, and copy that set;
  - `build.gradle` and `gradle/libs.versions.toml` as that render's;
  - `src/main/resources/db/changelog/` split into `tenant/`, `ref/` and `platform/` as guide §18
    lays them out, with the masters it names:
    - appointment: `patient`, `doctor` and `appointment` (with its `version` column) under
      `tenant/`;
    - reporting: `appointment_view` under `tenant/`;
    - the infrastructure tables wherever guide §18 puts each;
    - the old `create-schema.sql` goes;
  - entities on tenant tables lose `schema = "appointment"` (and `"reporting"`). No entity uses
    `ref`;
  - `application.properties`: the tenancy settings guide §18 lists (switch from
    `ELIOO_TENANCY_ENABLED`, default `false`; the database aliases from the environment). With
    tenancy off the service runs exactly as before;
  - `TenancyArchitectureTest`: the kit's three tenancy rules (plan 1 Task 13), as the render lays it down;
  - integration tests: the existing ones keep passing with tenancy off. New:
    - appointment `integration/tenant/TenantIsolationIntegrationTest`;
    - reporting `integration/tenant/ReportingTenantIntegrationTest`.

    Both use plan 1's Testcontainers base with the bootstrap SQL and two tenant schemas.
- `CLAUDE.md`: one line saying the demo runs with or without tenancy, and how
  (`docker-compose.tenancy.yml`, Task 14).

**Interfaces (Consumes):**
- plan 1's tenancy layer: `Caller.tenantId`, the tenant transaction, the `migrate` run mode
  (`--elioo.migrate=deploy|watch`), the placement read model;
- guide §18's settings and changelog layout.

The demo's own `core/` is kept; only the pieces the `--tenancy` render adds or changes are copied.

- [ ] **Step 1: Write the failing tests.**
  - `TenantIsolationIntegrationTest`:
    - `doctorsListedOnlyForTheCallersTenant`: doctors registered as `acme` and as `beta` through
      the API (JWTs with `tenant_id`); `GET /api/v1/appointment/patient/doctors` as an `acme`
      patient lists only the `acme` doctor;
    - `rowLandsInTenantSchema`: `select count(*) from t_acme.doctor` is 1, and from `t_beta.doctor`
      is 1;
    - `subjectRefDoctorIsTenantScoped`: an `api-client` token for `partner` with
      `X-Subject-Ref: dr-001` registers a doctor, and the same reference under another tenant
      finds none.
  - `ReportingTenantIntegrationTest.eventLandsInHeaderTenantSchema`: an
    `appointment.appointment.v1` record with header `tenant-id: acme` lands in
    `t_acme.appointment_view` only.
- [ ] **Step 2:** Run `(cd demo && ./gradlew build)`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `(cd demo && ./gradlew build)`. Expected: `BUILD SUCCESSFUL`, with the
  earlier integration tests unchanged and green.
- [ ] **Step 5:** Commit `feat(demo): appointment and reporting on the tenancy layer, changelogs split, isolation tests`.

### Task 13: The servlet demo on the tenancy layer

**Files:** Task 12 under `demo-servlet/`, in servlet form. The render to diff is
`bash scripts/build-sample.sh --stack servlet --tenancy`. Same tests, same names.

- [ ] **Step 1:** Write the failing tests (Task 12's list).
- [ ] **Step 2:** Run `(cd demo-servlet && ./gradlew build)`. Expected: FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run `(cd demo-servlet && ./gradlew build)`. Expected: `BUILD SUCCESSFUL`.
- [ ] **Step 5:** Commit `feat(demo-servlet): appointment and reporting on the tenancy layer, changelogs split, isolation tests`.

### Task 14: The demos' tenancy overlay in compose

**Ruling R21:**
- Tenancy in a demo is a compose overlay: `docker compose -f docker-compose.yml -f docker-compose.tenancy.yml up -d`.
- `docker-compose.yml` is unchanged, so the plain demo, `tests/gateway/up.sh` and the earlier
  smokes stay single-tenant and green.
- Plan 4 adds its analytics pieces to this overlay, or to a third file beside it.

**Files** (each in `demo/` and `demo-servlet/`, the same apart from the images):
- Create `docker-compose.tenancy.yml`. The demo's tenants:

  | Slug | Mode | Placements (appointment, reporting) | Host or identity (plan 2 R9) |
  |---|---|---|---|
  | `acme` | `realm` | shared: `appointment-shared`, `reporting-shared` | host `acme.localhost`, realm `t-acme` |
  | `beta` | `organization` | shared | organization alias `beta` in realm `demo` |
  | `hosp` | `realm` | own: `appointment-hosp`, `reporting-hosp` | host `hosp.localhost`, realm `t-hosp` |
  | `partner` | `api-client` | shared | client `api-partner` in realm `demo`, `limits.requestsPerSecond: 5` |

  - **Database aliases** (one alias holds one context, plan 2 R11; the services' `elioo.tenancy.databases`
    keys and the registry's `databases` keys are the same names):
    - `appointment-shared` → `postgres`/`appointment`, `appointment-hosp` → `hosp-postgres`/`appointment`
      (appointment's `platform-database` is `appointment-shared`);
    - `reporting-shared` → `reporting-postgres`/`reporting`, `reporting-hosp` → `hosp-postgres`/`reporting`
      (reporting's `platform-database` is `reporting-shared`).
  - **Databases:**
    - add `hosp-postgres` (`postgres:17-alpine`), with an init script creating the two
      databases;
    - every Postgres (`postgres`, `reporting-postgres`, `hosp-postgres`) mounts
      `tenancy/postgres-init/` at `/docker-entrypoint-initdb.d/`: a copy of plan 1's bootstrap SQL for the
      right service, then plan 2's `docker/context-db-bootstrap.sql` (`tenant_provisioner`), in that order.
  - **Registry:** add `tenant-registry-postgres` (`postgres:17-alpine`) and `tenant-registry`
    (`${TENANT_REGISTRY_IMAGE:-elioo-tenant-registry:local}`), with the environment plan 2's README
    lists:
    - its database;
    - Kafka;
    - Keycloak admin (`http://keycloak:8080`, master admin);
    - the provisioning logins (`tenant_provisioner`) per alias above, and the contexts `appointment`
      (default `appointment-shared`, services `[appointment]`) and `reporting` (default
      `reporting-shared`, services `[reporting]`);
    - `base-domain` `localhost`;
    - the gateway client id `demo-gateway`, and its secret read from the `demo-secrets` volume;
    - `keycloak.gateway-origin` `http://{host}:${GATEWAY_PORT:-8080}`, so each realm's redirect and
      post-logout URIs match the port the browser uses (plan 2 Task 7);
    - `keycloak.api-client-roles` `doctor`;
    - the overlay env `tenancy/overlay.env` (the demo realm's values: `SYSTEM_AUDIENCE`, `ROLES`, the gateway
      and mobile clients), mounted read-only;
    - the audit switch on (`elioo.tenant-registry.audit.enabled=true`);
    - `REGISTRY_STEP_POLL=2s`, so an offboarding runs its steps in seconds;
    - its port on `127.0.0.1:${TENANT_REGISTRY_PORT:-18295}`.
  - **Migrators:** add `appointment-migrate` and `reporting-migrate`. Each is the service's own
    image with `command: ["--elioo.migrate=watch"]`, one replica, the migrator credentials
    (`MIGRATOR_DB_USERNAME`, `MIGRATOR_DB_PASSWORD`), every alias, `ELIOO_EXPORT_DESTINATION=file:/exports`
    (a shared volume) and the healthcheck `test -f /tmp/elioo-migrate.ready` (plan 1 R22).
  - **Overrides of the existing services:**
    - `appointment` and `reporting`: `ELIOO_TENANCY_ENABLED=true`, the aliases, the app logins
      `app_appointment` and `app_reporting`, and `depends_on` their migrator being healthy;
    - `gateway`: `ELIOO_TENANCY_ENABLED=true`, `SPRING_PROFILES_ACTIVE=demo,tenancy` and
      `gateway/application-tenancy.yml` mounted;
    - `audit`: `AUDIT_TENANCY_ENABLED=true`, `AUDIT_TENANT_ISSUER_BASE_URI=http://keycloak:8080/realms/` and
      `AUDIT_TENANT_EXPORT_DESTINATION=file:/exports`, so it answers the registry's `remove-audit` and
      `export` commands (plan 2 Tasks 11–12);
    - `kafka-topics`: also creates `platform.tenant.v1`, `platform.tenant-migration.v1`,
      `platform.tenant-command.v1` and `platform.tenant-command-result.v1`, from copies in `kafka/topics/`;
    - `overlay`: `TENANCY=shared-realm` on realm `demo`, so the shared realm has organizations, the
      `organization` scope with its mappers, and the roles `platform-admin` and `platform-auditor` (plan 2
      Task 6);
    - `seed`: the overlay's `ROLES` gain `platform-admin`, and `platform-admin1` (role
      `platform-admin`) is seeded.
  - **Tenant seed:** add `tenant-seed`, a one-shot on the overlay image, that runs
    `tenancy/seed-tenants.sh` after the registry and the migrators are healthy.
  - Header comment: how to run it, the hosts to open
    (`http://acme.localhost:8080/oauth2/authorization/keycloak`, `http://app.localhost:8080/...`)
    and that `*.localhost` resolves to 127.0.0.1 in browsers.
- Create `gateway/application-tenancy.yml`: `elioo.tenancy.enabled: true` and Task 4's three
  groups (`app.localhost`, `api.localhost`). `elioo.gateway.tenancy.bootstrap-servers` comes from
  `KAFKA_BOOTSTRAP_SERVERS`.
- Create `tenancy/tenants/{acme,beta,hosp,partner}.json`: the registry's create bodies.
  - **Offboarding:** `beta` has `exportRequired: false`, `graceDays: 0` and
    `dataRetentionDays: 0`; the others keep the defaults.
  - **Placements:** as the table above.
- Create `tenancy/seed-tenants.sh`. It is idempotent, uses `set -u -o pipefail`, and prints one
  line per step and never a secret. It:
  1. gets a `platform-admin1` token from realm `demo`;
  2. creates each tenant unless it exists, and waits up to 180 s for each to be `active`;
  3. in realms `t-acme` and `t-hosp`, runs the overlay again with `TENANCY=tenant-realm`,
     `TENANT_ID=<slug>`, `KC_REALM=t-<slug>`, `GATEWAY_ORIGINS` as the registry set them, and
     `--test-client`, so each has the conformance client;
  4. creates `patient1` and `doctor1` there, each with its realm role and `DEMO_USER_PASSWORD`;
  5. in realm `demo`, creates `beta-patient1` and `beta-doctor1` and adds both as members of
     organization `beta`;
  6. checks that `api-partner`'s service account holds the realm role `doctor` (the registry gave it).
- Create `tenancy/postgres-init/` (plan 1's bootstrap SQL copied per service, plan 2's
  `context-db-bootstrap.sql`, and `hosp-databases.sql`), `tenancy/overlay.env`, and
  `kafka/topics/platform.tenant.v1.yaml`, `platform.tenant-migration.v1.yaml`,
  `platform.tenant-command.v1.yaml` and `platform.tenant-command-result.v1.yaml` (copies of plan 2's).
- Modify `scripts/check-skill.sh`: the demos' `kafka/topics` copy check covers the four new files,
  and a new check says the two demos' `docker-compose.tenancy.yml` differ only in image names
  (`diff` after `sed` of the image lines).
- Modify `scripts/build-demo-images.sh`: also
  `bash scripts/build-tenant-registry.sh --image "$TENANT_REGISTRY_IMAGE"`
  (default `elioo-tenant-registry:local`), with that tag in the header comment.
- Modify `tests/lib/demo-auth.sh`:
  - `DEMO_REALM` (default `demo`) in `demo_token_init`'s `-r` and in the default token URL;
  - `DEMO_TOKEN_SCOPE` (default `openid`) in the token request.

  Callers that set neither see no change.

- [ ] **Step 1:** Run `bash scripts/check-skill.sh platform` with the new check written first.
  Expected: `FAIL platform: demo/docker-compose.tenancy.yml missing`.
- [ ] **Step 2:** Write the files for both demos.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`, then
  `docker compose -f demo/docker-compose.yml -f demo/docker-compose.tenancy.yml config -q` and the
  same in `demo-servlet/`. Expected: every part `ok`, and both configs valid with no output.
- [ ] **Step 4:** Check the plain demo is untouched: `bash scripts/build-gateway.sh --up`.
  Expected: `ok   gateway --up (demo)`. Free disk first; afterwards
  `docker image ls 'elioo-gw-smoke-*'` must be empty (the smoke removes its tags), and
  `docker builder prune -f` runs.
- [ ] **Step 5:** Commit `feat(demo): tenancy overlay in compose: registry, realms, organization, own database, migrators, four tenants`.

### Task 15: The tenancy smoke

**Files:**
- Create `tests/tenancy/up.sh <demo dir>`, in the style of `tests/gateway/up.sh`:
  - `set -euo pipefail`; `step`, `fail`, `call`, `expect`, `header` and `code_of` as there;
  - the 5 GB check first;
  - compose project `elioo-tn-smoke-<demo>`, with both compose files;
  - every host port moved off the defaults (`GATEWAY_PORT=58080`, `GATEWAY_MANAGEMENT_PORT=58081`,
    `TENANT_REGISTRY_PORT=58295`, and the rest as `tests/gateway/up.sh` sets them);
  - `R=(--resolve <h>:58080:127.0.0.1 …)` for `app.localhost`, `api.localhost`, `auth.localhost`,
    `acme.localhost` and `hosp.localhost`;
  - images built under `elioo-tn-smoke-*:<demo>` tags through `scripts/build-demo-images.sh`, and
    removed on exit unless `SMOKE_KEEP_IMAGES=1`; `SMOKE_KEEP_STACK=1` as in the gateway smoke.
- Create `tests/tenancy/lib/registry.sh`. It holds the only copies of the registry's call paths
  (from plan 2's README): `registry_token`, `registry_status <slug>` (`GET /api/tenants/{id}`,
  `data.status`), `registry_suspend <slug>` and `registry_offboard <slug>`. It also holds
  `tenant_token <slug> <user>`, which prints a user token for a tenant: realm `t-<slug>` for a `realm`
  tenant, else realm `demo` with `DEMO_TOKEN_SCOPE="openid organization:<slug>"`, through
  `tests/lib/demo-auth.sh`. Plan 4's analytics smoke sources it.
- Modify `scripts/build-gateway.sh`:
  - **Ruling R25:** `--up` takes the modifier `--tenancy`, which runs `tests/tenancy/up.sh` instead of
    `tests/gateway/up.sh`;
  - log `build/gateway-logs/up-tenancy-<demo>.log`;
  - output `ok   gateway --up --tenancy (<demo>)`;
  - `--tenancy` without `--up` is a usage error (exit 2).

**The smoke.** Each step prints `== <step>`. A failure prints `FAIL: …` and the last 80 lines of the
relevant service's log.
1. **Start-up:**
   - `compose up -d`;
   - wait for `overlay`, `seed` and `tenant-seed` to exit 0 (`tenant-seed` up to 300 s);
   - gateway readiness `UP` within 180 s, with `components.tenantRegistry.status` `UP` and
     `details.tenants` = 4.
2. **Placement:**
   - `psql` in `postgres` lists schemas `t_acme`, `t_beta` and `t_partner`, and not `t_hosp`;
   - in `hosp-postgres`, database `appointment` has `t_hosp`;
   - `reporting-postgres` mirrors `postgres`.
3. **Isolation** (tokens through `tenant_token`: realm `t-<slug>` through `DEMO_REALM`, organization
   tokens with `DEMO_TOKEN_SCOPE="openid organization:beta"`):
   - as `doctor1` on `acme.localhost`, `POST /api/v1/appointment/doctor/me`
     `{"fullName":"Acme Doctor",…}` is 201; likewise "Hosp Doctor" on `hosp.localhost`, and "Beta
     Doctor" as `beta-doctor1` on `app.localhost`;
   - `GET /api/v1/appointment/patient/doctors` as each tenant's patient lists exactly its own
     doctor's name;
   - `select count(*) from t_acme.doctor` is 1 in `postgres`.
4. **Caller tenant header ignored:** the `acme` patient's call with `X-Tenant: beta` and
   `baggage: tenantId=beta` still lists only "Acme Doctor".
5. **Mismatch:**
   - an `acme` token on `hosp.localhost` is 401 `AUTH_REQUIRED`;
   - a `beta-patient1` token on `api.localhost` doctor routes is 403 `TENANT_MODE_MISMATCH`;
   - an unknown host (`--resolve nope.localhost:…`) is 404.
6. **api-client:**
   - a client-credentials token for `api-partner` (secret read with `kcadm`, as
     `demo_token_init` reads secrets) on `api.localhost`;
   - `POST /api/v1/appointment/doctor/me` with `X-Subject-Ref: dr-001` is 201;
   - `GET /doctor/me` with `dr-001` is 200 with that name;
   - with `dr-002` it is 404;
   - without a token it is 401;
   - `docker compose logs appointment` shows `userId` = `ref:dr-001` on the request's `Trace-Id`.
7. **Per-tenant rate:**
   - 30 parallel partner calls (`xargs -P 30`, distinct references) give at least one 429
     `RATE_LIMITED`;
   - an `acme` call in the same second is 200.
8. **Realm sign-in from the host:**
   - `GET http://acme.localhost:58080/oauth2/authorization/keycloak`'s `Location` holds
     `/realms/t-acme/`;
   - the full sign-in as `patient1` through Keycloak's form (`demo_form_action`,
     `demo_kc_cookies` with `DEMO_KC_COOKIE_HOST=auth.localhost`) ends with `SESSION` and
     `XSRF-TOKEN` cookies for `acme.localhost`;
   - `GET /api/v1/appointment/patient/doctors` with the cookie is 200 and lists "Acme Doctor".
9. **Suspension:**
   - `registry_suspend hosp`;
   - within 30 s a `hosp` call is 403 `TENANT_SUSPENDED`, and an `acme` call is still 200.
10. **Activity:** `kafka-console-consumer --topic gateway.activity.v1 --from-beginning --property print.headers=true --timeout-ms 10000`
    shows a record with header `tenant-id:acme` and `"tenantId":"acme"`.
11. **Offboarding:**
    - `registry_offboard beta`; within 30 s a `beta` call is 403 `TENANT_SUSPENDED`;
    - within 120 s `registry_status beta` is `removed`;
    - then a `beta` token is 401 `AUTH_REQUIRED`;
    - `t_beta` is gone from `postgres` and `reporting-postgres`, and
      `select count(*) from pg_roles where rolname like 't_beta\_\_%'` is 0.
12. Print `SMOKE OK`, then tear down with `down -v`.

- [ ] **Step 1:** Write `tests/tenancy/up.sh`, the helper and the `--tenancy` modifier. Run
  `bash scripts/build-gateway.sh --up --tenancy`. Expected: the first failing step is named in
  `FAIL gateway: smoke test failed (demo)`. Fix in the demo or the gateway, never by weakening a
  step.
- [ ] **Step 2:** Run `bash scripts/build-gateway.sh --up --tenancy`. Expected:
  `ok   gateway --up --tenancy (demo)`, and the log ends `SMOKE OK`.
- [ ] **Step 3: Prune.** Remove the images this pass built:
  - `docker image rm` of `elioo-tn-smoke-gateway:demo`, `elioo-tn-smoke-appointment:demo`,
    `elioo-tn-smoke-reporting:demo`, `elioo-tn-smoke-flags-server:demo`,
    `elioo-tn-smoke-audit:demo`, `elioo-tn-smoke-keycloak-overlay:demo` and
    `elioo-tn-smoke-tenant-registry:demo` (the smoke's cleanup does this; check that
    `docker image ls 'elioo-tn-smoke-*'` is empty);
  - then `docker builder prune -f` and `docker volume prune -f`.

  Check free disk is still 5 GB or more.
- [ ] **Step 4:** Run `bash scripts/build-gateway.sh --up --tenancy --demo servlet`. Expected:
  `ok   gateway --up --tenancy (demo-servlet)`. Prune as in Step 3, with tag suffix
  `:demo-servlet`.
- [ ] **Step 5:** Commit `test(tenancy): --up smoke: isolation, placement, api-client subject refs, per-tenant limit, suspension, offboarding`.

### Task 16: Guide §6 and §7, RULES.md, README and final verification

**Files:**
- Modify `guide/06-inbound.md`: inside `### Behind the gateway`, a new `#### Tenancy at the gateway`
  before the paragraph on `jwk-set-uri`. It covers:
  - route groups, one mode each;
  - how each mode finds the tenant (realm from the issuer, organization from the active
    organization through introspection, api-client from the client);
  - the token relayed unchanged, never a tenant header;
  - what a service sees: never `X-Tenant`, tenant baggage or a caller's tenant header;
    `X-Subject-Ref` only on an `api-client` group from a client token;
  - the refusals table extended with `TENANT_NOT_READY` (503, `Retry-After: 5`, "the tenant is
    new, retry"), `TENANT_SUSPENDED` (403) and `TENANT_MODE_MISMATCH` (403);
  - readiness waiting for `platform.tenant.v1`;
  - web sign-in per host, and the tenant-code page;
  - a pointer to `platform/gateway/README.md` `## Tenancy` and to guide §18.

  Rules added to `### Rules`:
  - `**Convention** With tenancy on, every non-public route the gateway serves belongs to one route group, and each group names one mode: realm, organization or api-client; a request in no group is 404. (accepted: P51)`
  - `**Convention** The gateway takes the tenant only from the introspected token and its copy of the registry; it strips X-Tenant, tenant baggage and X-Subject-Ref from every request, and passes X-Subject-Ref on only on an api-client group from a client token. (accepted: P51)`
- Modify `guide/07-logging.md` `### At the gateway`:
  - the access line and the MDC carry `tenantId` once the tenant is resolved;
  - the activity record carries `tenantId`, the Kafka header `tenant-id` and the key
    `<tenant>:<user or IP>`, and a record with no tenant is still valid on that platform topic;
  - the gateway puts no `tenantId` in baggage.
- Modify `scripts/check-skill.sh`: the §6 phrases gain `Tenancy at the gateway|TENANT_MODE_MISMATCH`,
  and the §7 phrases gain `tenant-id`.
- Regenerate `RULES.md`: `python3 scripts/rules-index.py > skills/elioo-java-style/RULES.md`.
- Modify `README.md` (repo): the layout gains `tests/tenancy/` and the demos'
  `docker-compose.tenancy.yml`.
- `SKILL.md` is not changed by this plan (plan 1 owns the tenancy trigger). Check it stays at 200
  lines or fewer.

- [ ] **Step 1:** Add the phrases to `check-skill.sh`. Run `bash scripts/check-skill.sh guide`.
  Expected: `FAIL guide: …` naming `Tenancy at the gateway`.
- [ ] **Step 2:** Write the guide text and the README, then regenerate `RULES.md`.
- [ ] **Step 3:** Run `bash scripts/check-skill.sh all`. Expected: every part `ok`.
- [ ] **Step 4: Final verification.** Free disk first. Prune between the `--up` rows as Task 15
  Step 3 says. Run each command; each must print the expected result:

  | Command | Expected |
  |---|---|
  | `bash scripts/build-gateway.sh` | `ok   gateway build (<n> tests)`, where n is the baseline plus this plan's tests, none skipped |
  | `bash scripts/build-gateway.sh --up` and `--up --demo servlet` | `ok` (the plain demos, single-tenant) |
  | `bash scripts/build-gateway.sh --up --tenancy` and `--up --tenancy --demo servlet` | `ok` |
  | `(cd demo && ./gradlew build)` and `(cd demo-servlet && ./gradlew build)` | `BUILD SUCCESSFUL` |
  | `bash scripts/build-audit.sh` | `ok` |
  | `bash scripts/build-sample.sh --tenancy` and `--stack servlet --tenancy` | `ok` (plan 1's, still green) |
  | `bash scripts/check-skill.sh all` | every part `ok` |

  Report the counts.
- [ ] **Step 5:** Commit `docs(skill): guide §6 tenancy at the gateway, §7 tenant in the access line and activity; RULES, README`.
  Then request the whole-branch review of this plan's commits.

---

## Self-review notes

- **Spec coverage:**

  | Spec | Task |
  |---|---|
  | T§5.2: modes per group | 4 |
  | T§5.2: tenant per mode | 5, 6 |
  | T§5.2: introspection against the issuer's realm | 5 |
  | T§5.2: membership through introspection | 5 (claims), 6 |
  | T§5.2: client to tenant | 6 |
  | T§5.2: `tenant_id` against the copy, 401 | 6 |
  | T§5.2: status | 6, 7 |
  | T§5.2: `TENANT_MODE_MISMATCH` | 6 |
  | T§5.2: strip headers | 4, 7 |
  | T§5.2: per-tenant rate | 8 |
  | T§5.2: sign-in per host, custom domain, tenant-code page | 10 |
  | T§5.2: organization choice | 10 (scope) |
  | T§5.2: issuer allowlist from the registry | 5 |
  | T§5.3 gateway side | 4, 7 |
  | T§5.5: readiness | 3 |
  | T§5.7: gateway row | 4–8, 10 |
  | T§5.7: activity row | 9 |
  | T§5.8: gateway bullet | 2–11 |
  | T§5.8: demos and smoke | 12–15 |
  | T§5.9 `callerTenantHeaderIsIgnored` | 7 |
  | Guide §6/§7 and RULES | 16 |

  Mobile "asks for the tenant code once" is the app's and the overlay's (a mobile client per
  realm, plan 2). The gateway's part is that the auth host serves every tenant realm (Task 5).
- **Types:** `TenantRecord`, `TenantDirectory`, `RouteGroup(s)`, `TokenClaims`,
  `TokenVerdict.Active(sub, claims)`, `TenantResolver`, `TenantDecision`, `TenantGate.Admit` and
  `GateAnswer` are used with the same names and signatures from Task 2 to Task 10.
  `GatewayAttributes.{ROUTE_GROUP, HOST_TENANT, TENANT, SUBJECT_REFS}` come from Task 4.
- **Opt-in:**
  - every tenancy bean sits behind `elioo.tenancy.enabled=true`;
  - each changed existing class keeps its old constructor or path: `TokenCheckWebFilter`,
    `RouteTable`, `AuthHostAllowlist`, `Rfc7662TokenCheck`, `Active`;
  - `TenancyOffIntegrationTest` and the unchanged suites prove it.
