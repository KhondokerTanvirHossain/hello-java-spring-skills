#!/usr/bin/env bash
# Content check for the elioo-java-style skill. Acts as the test suite for a
# repository that holds text, not a program.
#
# Usage: bash scripts/check-skill.sh [--strict] <part> [<part> ...]
#   parts: names | decisions | guide | templates | kit | skill | hygiene | platform | changesets | selftest | all
#   or one platform part: platform_gateway | platform_tenant_registry | platform_analytics | platform_audit_core
# Exit 0 when every requested part passes; otherwise prints one
# "FAIL <part>: <reason>" line per failure and exits 1.
# A check that needs a missing tool (PyYAML, promtool, shellcheck, jq) prints "skip <part>: <what>", and its part ends with
# "skipped <part>" instead of "ok". A skip does not fail the run unless --strict (or CHECK_SKILL_STRICT=1) is given; run
# strict wherever "green" must mean every check ran.
#
# BSD/macOS compatible (grep, awk, find); no GNU-only flags.

set -u
cd "$(dirname "$0")/.." || exit 2

S=skills/elioo-java-style
FAILS=0
SKIPS=0
SKIPPED=()
STRICT=${CHECK_SKILL_STRICT:-0}

fail() { echo "FAIL $1: $2"; FAILS=$((FAILS + 1)); }
# skip <part> <what>: a check that could not run. Strict mode counts it as a failure.
skip() {
  SKIPS=$((SKIPS + 1)); SKIPPED+=("$1")
  if [ "$STRICT" = 1 ]; then fail "$1" "skipped (strict): $2"; else echo "skip $1: $2"; fi
}
# ok <part>: "ok", or "skipped" when a check of the part (or of a sub-part "<part>_...") did not run.
ok() {
  local p
  for p in ${SKIPPED[@]+"${SKIPPED[@]}"}; do
    case $p in "$1"|"$1"_*) echo "skipped $1 (some checks did not run; see the skip lines)"; return ;; esac
  done
  echo "ok   $1"
}
# copy_fault <copy path> <original>: "differs from <original>", or "is missing" when the copy is not there at all.
copy_fault() { if [ -e "$1" ]; then echo "differs from $2"; else echo "is missing (a copy of $2)"; fi; }

# --- names -----------------------------------------------------------------
# Employer, client and platform names never appear in the repository. The names are kept here only as SHA-256 hashes
# of the lower-cased word, so this file does not spell them. Every file git tracks or would add (tracked, plus untracked
# files that .gitignore does not exclude) is scanned, binaries skipped. A word is a run of [A-Za-z0-9._-]; each part of
# it split at '.', '_', '-' and camelCase, and each pair of neighbouring parts with their separator, is hashed, so the
# check also finds a name inside a package, path or identifier. A hit prints the path and line only.
# To add a name: printf %s '<name in lower case>' | shasum -a 256
NAME_HASHES='
aeda5e0ad332115d3e9c245099fb76439ddd34e45682b7fb1b431efeff4759ca
32fc91ae4937f80906bfa2df1f38a109e0bf074a732ff08d2530a865f1927714
b9aeb46c5d515708882081050fd1c38ce58c2b064bad170b173882dc42325864
9b3f4a4c42b58da7dba3bb10f66f980dd78a25b6556d4614e474a09efef74ceb
9d96d9d5b1addd7e7e6119a23b1e5b5f68545312bfecb21d1cdc6af22b8628b8
bce3b2cf287a844205c63fe22b2c30172d87044589311404eddd27e2caa4282c
9b42b868bac24ab40d4d65010e96adf4582407fda2141bb615f4199778ac4452
f18711d7c220c3d94866e2a5ed0439a084d9c65db49dd55a1a8763b5e2d73e98
'
check_names() {
  local before=$FAILS hits rc
  hits=$(
    { git ls-files -z --cached --others --exclude-standard 2>/dev/null \
        || find . -path ./.git -prune -o -type f -print0; } |
    python3 -I -c '
import hashlib, re, sys
wanted = set(sys.argv[1].split())
word = re.compile(r"[A-Za-z0-9._-]+")
part = re.compile(r"[._-]+|(?<=[a-z0-9])(?=[A-Z])")
cache = {}
def named(w):
    if w not in cache:
        cands = set()
        pieces = part.split(w)
        seps = [m.group(0) for m in part.finditer(w)]
        for i, p in enumerate(pieces):
            cands.add(p.lower())
            if i + 1 < len(pieces):
                cands.add((p + seps[i] + pieces[i + 1]).lower())
        cands.add(w.lower())
        cache[w] = any(hashlib.sha256(c.encode()).hexdigest() in wanted for c in cands if c)
    return cache[w]
paths = [p for p in sys.stdin.buffer.read().decode("utf-8", "surrogateescape").split("\0") if p]
for path in sorted(set(paths)):
    try:
        data = open(path, "rb").read()
    except OSError:
        continue
    if b"\0" in data[:8000]:
        continue
    for n, line in enumerate(data.decode("utf-8", "replace").splitlines(), 1):
        if any(named(w) for w in word.findall(line)):
            print("%s:%d" % (path.removeprefix("./"), n))
' "$NAME_HASHES"
  ); rc=$?
  [ $rc -eq 0 ] || fail names "the scan did not run (python3 exit $rc)"
  if [ -n "$hits" ]; then
    while IFS= read -r line; do fail names "forbidden name at $line"; done <<< "$hits"
  fi
  [ $FAILS -eq $before ] && ok names
}

# --- decisions ---------------------------------------------------------------
# Prints "<id> <status>" for every "## P<n> " entry (first Status: line inside it).
decision_statuses() {
  awk '
    /^## P[0-9]+ / { id = $2; seen[id] = 0; next }
    /^## /         { id = ""; next }
    /^Status: / && id != "" && !seen[id] { print id, $2; seen[id] = 1 }
  ' "$1"
}

check_decisions() {
  local before=$FAILS f=$S/decisions.md n count st expected
  [ -f "$f" ] || { fail decisions "$f missing"; return; }
  for n in $(seq 1 18); do
    count=$(grep -c "^## P$n " "$f")
    [ "$count" -eq 1 ] || fail decisions "heading '## P$n ' appears $count times (want 1)"
  done
  local statuses; statuses=$(decision_statuses "$f")
  for n in $(seq 1 18); do
    st=$(printf '%s\n' "$statuses" | awk -v id="P$n" '$1 == id { print $2 }')
    case $n in 8|15) expected=rejected ;; *) expected=accepted ;; esac
    [ "$st" = "$expected" ] || fail decisions "P$n status '${st:-none}' (want $expected)"
  done
  # Entries after P13 may exist (later proposals); each needs a valid status.
  while read -r id st; do
    case $st in accepted|rejected|proposed) ;; *) fail decisions "$id status '$st' not accepted|rejected|proposed" ;; esac
  done <<< "$statuses"
  grep -q '^## Next id: P[0-9][0-9]*' "$f" || fail decisions "missing '## Next id: P<n>' line"
  grep -q '^## Team review 2026-11-21' "$f" || fail decisions "missing '## Team review 2026-11-21' section (D1-D20)"
  grep -q '^## Fixed defects' "$f" || fail decisions "missing '## Fixed defects' section (D20)"
  for n in $(seq 1 20); do
    grep -q "^| D$n |" "$f" || fail decisions "team review table has no row for D$n"
  done
  [ $FAILS -eq $before ] && ok decisions
}

# --- guide -------------------------------------------------------------------
GUIDE_HEADINGS='## 0. How to use this guide
## 1. Repository shape
## 2. Gradle
## 3. Shared modules
## 4. Package layout, file by file
## 5. Naming and dependency direction
## 6. Inbound: controllers and functional repos
## 7. Logging
## 8. Errors and responses
## 9. Persistence
## 10. Liquibase
## 11. Tests
## 12. Build and ship
## 13. Adding a slice
## 14. Decisions
## 15. Feature flags
## 16. Messaging
## 17. Audit and activity
## 18. Tenancy
## 19. Analytics'

# Required fixed-string phrases per section, "|"-separated.
guide_phrases() {
  case $1 in
    1)  echo 'shared/|services/|single module' ;;
    2)  echo 'libs.versions.toml|integrationTest|-parameters|JavaLanguageVersion.of(25)|testcontainers.version|checkstyleIntegrationTest|spring-boot-starter-test|extendsFrom implementation|spring-boot-starter-liquibase|gradle-9.9.2|4.1.3|spring-boot-starter-opentelemetry' ;;
    3)  echo 'AutoConfiguration.imports|@ConditionalOnMissingBean|elioo.|java-library|maven-publish|implementation|internal|GitHub Packages|interface ErrorCode|ten steps|escape hatch|elioo.web.request-log|decided: D3' ;;
    4)  echo 'adapter/in/controller|application/port/in/dto/request|adapter/out/persistence/entity|adapter/out/api|core/|src/integrationTest|adapter/in/messaging' ;;
    5)  echo '*UseCase|*PersistenceAdapter|*EntityMapper|*ResponseMapper|ArchitectureTest|.block()|Clock|LocalDate|timestamptz|decided: D2|no_clock_free_now|record|dtos_are_records|slices_share_dtos_not_domain|L1|checkstyleDomain' ;;
    6)  echo '@RestController|@Valid|adapter/in/router|adapter/in/handler|@RouterOperations|One style per service|elioo.security.mode|mockJwt|TestJwts|404, not 403|mock-oauth2-server|decided: D4|PageSizeRule|max-page-size|realm_access.roles|names the system|jwk-set-uri|roles-claim|IdempotencyKey|Idempotency-Key|Behind the gateway|accepted: P49|Tenancy at the gateway|TENANT_MODE_MISMATCH' ;;
    7)  echo 'ErrorCodes.of|e.getMessage()|PiiMasker|DEBUG|header names|once|context-propagation|keep their exception messages|userId|decided: D17|decided: D18|stdout|one JSON object per line|accepted: P43|traceparent|client-request-id|accepted: P42|baggage|At the gateway|gateway.activity.v1|tenant-id' ;;
    8)  echo 'AppException|ErrorCode|ProblemDetail|ApiResponse|GlobalExceptionHandler|Mono.usingWhen|RFC 9457|decided: D1|HTTP_<status>|HandlerMethodValidationException|CannotCreateTransactionException|IDEMPOTENCY_KEY_REUSED|IDEMPOTENCY_IN_PROGRESS' ;;
    9)  echo 'Persistable<UUID>|selectByCriteria|findById|updateByFilter|TransactionalOperator|BaseService|SafeRepository|circuit breaker|MapStruct|unmappedTargetPolicy|decided: D9|UUIDv7|@CreatedBy|@Transactional|no_unfiltered_repository_reads|constraintName|decided: D8|selectAcrossOwnersByCriteria|findOwnedForUpdate|FOR UPDATE|IdempotencyPort.claim|idempotency_key|CachedLookup|serve-stale-for|read model|PublishedEntity' ;;
    10) echo 'db.changelog-master.yaml|include|COMMENT ON|deleted_at IS NULL|CHECK|P13|--changeset|--rollback|decided: D12' ;;
    11) echo '@Nested|@DisplayName|StepVerifier|information_schema|WireMock|@EnabledIfEnvironmentVariable|both directions' ;;
    12) echo 'Checkstyle|Spotless|JaCoCo|GitHub Actions|GHCR|Dockerfile|rest.http|USER 10001|jarmode=tools|MaxRAMPercentage|docker-compose.yml|decided: D14|otel-collector|grafana/otel-lgtm|OTEL_EXPORTER_OTLP_ENDPOINT' ;;
    13) echo 'TDD|Postgres Testcontainers' ;;
    15) echo '@Unreleased|FEATURE_DISABLED|FeatureSwitches|HTTP_404|route.<METHOD>.<pattern>|never authorization|one switch per port type|*SwitchConfig|The flags server|/flags/registrations|register-token|never routed by the gateway|platform/flags-server' ;;
    16) echo 'OutboxWriter|outbox_event|pg_try_advisory_lock|source_version|ON CONFLICT|deleted = true|tombstone|.dlt.|block()|adapter/in/messaging|publishesChangeInSameTransaction|republish|platform/kafka|request/reply' ;;
    17) echo '@AuditSecret|@AuditSubject|AuditOutbox|auditsChangeInSameTransaction|auditsSensitiveRead|doesNotAuditFailedRead|findByIdForUpdate|VIEW_RECORD|.audit.v1|platform/audit|<slug>/<topic>:<partition>' ;;
    19) echo 'analytics_<service>|allowlist.yaml|allowlist.lock|reason-identifying|identifying-columns.txt|wal_level=logical|Replica identity|KeepStoredValues|HmacHash|TenantId|render-connector.sh|cdc.signal|connect.configs|sources.yaml|analytics-viewer|analytics-admin|FORCE ROW LEVEL SECURITY|DOWNSTREAM_UNAVAILABLE|ANALYTICS_ENABLED|ANALYTICS_CDC_PASSWORD|AnalyticsAllowlistTest|GO-LIVE.md|accepted: P52' ;;
    18) echo 'TenantContext|SET LOCAL search_path|WITH INHERIT FALSE|no_tenant|platform.tenant.v1|platform.tenant-migration.v1|platform.tenant-command.v1|--elioo.migrate=deploy|--elioo.export|MigrationStep|elioo.tenancy.isolation=rls|X-Subject-Ref|TENANT_NOT_READY|tenant_entities_name_no_schema|tenantRegistry|accepted: P51' ;;
  esac
}

# Prints the body of section N (heading line included, up to the next "## ").
guide_section() {
  awk -v n="$2" '
    /^## [0-9]+\. / { split($2, a, "."); inside = (a[1] == n) }
    inside { print }
  ' "$1"
}

check_guide() {
  local before=$FAILS n body rules badges phrase g heads
  [ -d "$S/guide" ] || { fail guide "$S/guide missing"; return; }
  [ ! -e "$S/GUIDE.md" ] || fail guide "GUIDE.md is back: the guide is guide/NN-*.md (accepted: P25)"
  # One file per section, named by its number, holding exactly that section's heading.
  for g in "$S"/guide/*.md; do
    n=$(basename "$g" | sed -nE 's/^([0-9][0-9])-[a-z0-9-]+\.md$/\1/p')
    [ -n "$n" ] || { fail guide "$(basename "$g"): not named NN-slug.md"; continue; }
    heads=$(grep -c '^## ' "$g")
    [ "$heads" -eq 1 ] || fail guide "$(basename "$g"): $heads level-2 headings (want 1)"
    grep -q "^## $((10#$n))\. " "$g" || fail guide "$(basename "$g"): its heading is not '## $((10#$n)). …'"
  done
  # RULES.md is generated from the guide and must match it.
  if ! diff -q <(python3 scripts/rules-index.py "$S/guide") "$S/RULES.md" >/dev/null 2>&1; then
    fail guide "RULES.md differs from the guide's rules: python3 scripts/rules-index.py > $S/RULES.md"
  fi
  local f; f=$(mktemp)
  cat "$S"/guide/[0-9][0-9]-*.md > "$f"
  local actual; actual=$(grep '^## ' "$f")
  if [ "$actual" != "$GUIDE_HEADINGS" ]; then
    fail guide "level-2 headings differ from the required 20 (§0–§19), in order:"
    diff <(printf '%s\n' "$GUIDE_HEADINGS") <(printf '%s\n' "$actual") | sed 's/^/       /'
  fi
  # §0 and §14 (how to use, decisions) carry no rules of their own.
  for n in $(seq 1 13) 15 16 17 18 19; do
    body=$(guide_section "$f" "$n")
    [ -n "$body" ] || { fail guide "§$n: section empty or missing"; continue; }
    rules=$(printf '%s\n' "$body" | awk '/^### Rules$/ { on = 1; next } /^### / { on = 0 } on')
    if ! printf '%s\n' "$body" | grep -q '^### Rules$'; then
      fail guide "§$n: no '### Rules' heading"
    else
      badges=$(printf '%s\n' "$rules" | grep -cE '^- \*\*(Enforced|Enforced \(kit\)|Convention)\*\*')
      [ "$badges" -ge 1 ] || fail guide "§$n: '### Rules' has no badge line"
      # A rule that names a stack type carries a [reactive] or [servlet] tag after its badge.
      local rl tag
      while IFS= read -r rl; do
        printf '%s\n' "$rl" | grep -qE '^- \*\*(Enforced|Enforced \(kit\)|Convention)\*\*' || continue
        tag=$(printf '%s\n' "$rl" | sed -nE 's/^- \*\*(Enforced|Enforced \(kit\)|Convention)\*\* \[([^]]*)\].*/\2/p')
        if [ -n "$tag" ]; then
          [ "$tag" = reactive ] || [ "$tag" = servlet ] || [ "$tag" = tenancy ] || fail guide "§$n unknown tag [$tag]: ${rl:0:60}"
        elif printf '%s\n' "$rl" | grep -qE 'Mono|Flux|R2dbc|R2DBC|WebFlux|WebClient|ServerHttpSecurity|StepVerifier|WebTestClient|reactive chain|JdbcClient|JdbcAggregateTemplate|RestClient|HikariCP|MockMvc|virtual thread'; then
          fail guide "§$n rule names a stack type but has no [reactive]/[servlet] tag: ${rl:0:60}"
        fi
      done <<< "$rules"
    fi
    IFS='|' read -r -a phrases <<< "$(guide_phrases "$n")"
    for phrase in "${phrases[@]}"; do
      printf '%s\n' "$body" | grep -qF -- "$phrase" || fail guide "§$n: missing phrase '$phrase'"
    done
  done
  guide_section "$f" 13 | grep -q '^12\. ' || fail guide "§13: the 12 numbered steps are missing (no '12. ' line)"
  # The §2 code blocks are the kit's build files, verbatim: a sample that drifts from the kit
  # teaches a build that is not the one proven by build-sample.sh.
  # Shared blocks sit under their own heading; stack blocks under `#### <name>` inside `### <Stack>`.
  # The servlet half is skipped while kit/servlet does not exist.
  gradle_pairs='Root build file||common/gradle/build.gradle
Version catalog||common/gradle/libs.versions.toml'
  for stack in reactive servlet; do
    [ -d "$S/kit/$stack" ] || continue
    sec="### $(printf '%s' "$stack" | awk '{ print toupper(substr($0,1,1)) substr($0,2) }')"
    gradle_pairs="$gradle_pairs
#### Service build file|$sec|$stack/gradle/service.build.gradle
#### The integrationTest suite|$sec|$stack/gradle/integration-test-suite.gradle"
  done
  while IFS='|' read -r heading sec rel; do
    [ -n "$heading" ] || continue
    [ "${heading#\#}" = "$heading" ] && heading="### $heading"
    block=$(awk -v sec="$sec" -v h="$heading" '
      /^### / { insec = (sec == "" || $0 == sec) }
      insec && $0 == h { on = 1; next }
      on && /^```/ { if (inb) exit; inb = 1; next }
      on && inb { print }' "$f")
    if [ -z "$block" ] || [ "$block" != "$(cat "$S/kit/$rel")" ]; then
      if [ -f "$S/kit/$rel" ]; then fail guide "§2 '$heading' block differs from kit/$rel"; else fail guide "§2 '$heading': kit/$rel is missing"; fi
    fi
  done <<< "$gradle_pairs"
  hits=$(grep -n 'patientId=PT' "$f")
  [ -z "$hits" ] || while IFS= read -r h; do fail guide "sample logs an identity-shaped patientId: $h"; done <<< "$hits"
  rm -f "$f"
  [ $FAILS -eq $before ] && ok guide
}

# --- templates ---------------------------------------------------------------
# Paths relative to templates/common, templates/reactive and templates/servlet (README.md stays at
# templates/). common/ holds what compiles against neither stack; each stack's folder the rest (spec §5.6).
TEMPLATE_COMMON_FILES='main/domain/{{Feature}}.java
main/domain/{{Feature}}Type.java
main/application/port/in/dto/request/Create{{Feature}}RequestDto.java
main/application/port/in/dto/response/{{Feature}}ResponseDto.java
main/adapter/out/persistence/entity/{{Feature}}Entity.java
main/adapter/out/persistence/mapper/{{Feature}}EntityMapper.java
main/application/mapper/{{Feature}}ResponseMapper.java
resources/db/changelog/create-{{table-kebab}}-table.sql
resources/db/changelog/master-include.yaml
test/domain/{{Feature}}Test.java
test/adapter/out/persistence/mapper/{{Feature}}EntityMapperTest.java'

TEMPLATE_REACTIVE_FILES='main/application/port/in/{{Feature}}UseCase.java
main/application/port/out/{{Feature}}PersistencePort.java
main/application/service/{{Feature}}Service.java
main/adapter/in/controller/{{Feature}}Controller.java
main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java
main/adapter/out/persistence/repository/{{Feature}}R2dbcRepository.java
main/adapter/out/persistence/repository/{{Feature}}R2dbcRepositoryImpl.java
main/adapter/out/api/{{Remote}}ClientAdapter.java
functional/adapter/in/router/{{Feature}}Router.java
functional/adapter/in/handler/{{Feature}}Handler.java
test/application/service/{{Feature}}ServiceTest.java
test/adapter/in/controller/{{Feature}}ControllerTest.java
integrationTest/{{Feature}}ApiIntegrationTest.java
integrationTest/{{Feature}}AuditingIntegrationTest.java
integrationTest/{{Feature}}PersistenceIntegrationTest.java'

# The servlet set: the reactive one in synchronous form, without functional files, plus the
# outbound adapter's WireMock test (spec §5.6).
TEMPLATE_SERVLET_FILES='main/application/port/in/{{Feature}}UseCase.java
main/application/port/out/{{Feature}}PersistencePort.java
main/application/service/{{Feature}}Service.java
main/adapter/in/controller/{{Feature}}Controller.java
main/adapter/out/persistence/{{Feature}}PersistenceAdapter.java
main/adapter/out/persistence/repository/{{Feature}}JdbcRepository.java
main/adapter/out/persistence/repository/{{Feature}}JdbcRepositoryImpl.java
main/adapter/out/api/{{Remote}}ClientAdapter.java
test/application/service/{{Feature}}ServiceTest.java
test/adapter/in/controller/{{Feature}}ControllerTest.java
test/adapter/out/api/{{Remote}}ClientAdapterTest.java
integrationTest/{{Feature}}ApiIntegrationTest.java
integrationTest/{{Feature}}AuditingIntegrationTest.java
integrationTest/{{Feature}}PersistenceIntegrationTest.java'

# The messaging set (GUIDE §16, accepted: P50), relative to templates/common/messaging,
# templates/reactive/messaging and templates/servlet/messaging: copied only by a slice that
# publishes its changes or keeps a copy of another's, to the same paths without messaging/.
TEMPLATE_COMMON_MESSAGING_FILES='main/adapter/out/messaging/{{Feature}}ChangedV1.java
main/adapter/in/messaging/dto/{{Source}}ChangedV1.java
main/application/port/in/dto/request/Apply{{Source}}ChangeRequestDto.java
main/domain/{{Source}}View.java
main/adapter/out/persistence/entity/{{Source}}ViewEntity.java
main/adapter/out/persistence/mapper/{{Source}}ViewEntityMapper.java
resources/db/changelog/create-{{source-kebab}}-view-table.sql
resources/db/changelog/messaging-include.yaml
test/adapter/out/messaging/{{Feature}}ChangedV1ContractTest.java
test/domain/{{Source}}ViewTest.java
test-resources/contracts/{{service}}.{{feature}}.v1.json'

TEMPLATE_REACTIVE_MESSAGING_FILES='main/application/port/out/{{Feature}}ChangePort.java
main/adapter/out/messaging/{{Feature}}ChangeAdapter.java
main/application/port/in/Apply{{Source}}ChangeUseCase.java
main/application/service/Apply{{Source}}ChangeService.java
main/application/port/out/{{Source}}ViewPort.java
main/adapter/in/messaging/{{Source}}ChangeListener.java
main/adapter/out/persistence/{{Source}}ViewPersistenceAdapter.java
main/adapter/out/persistence/repository/{{Source}}ViewR2dbcRepository.java
main/adapter/out/persistence/repository/{{Source}}ViewR2dbcRepositoryCustom.java
main/adapter/out/persistence/repository/{{Source}}ViewR2dbcRepositoryImpl.java
test/application/service/Apply{{Source}}ChangeServiceTest.java
integrationTest/{{Feature}}OutboxIntegrationTest.java
integrationTest/{{Source}}ChangeListenerIntegrationTest.java'

TEMPLATE_SERVLET_MESSAGING_FILES='main/application/port/out/{{Feature}}ChangePort.java
main/adapter/out/messaging/{{Feature}}ChangeAdapter.java
main/application/port/in/Apply{{Source}}ChangeUseCase.java
main/application/service/Apply{{Source}}ChangeService.java
main/application/port/out/{{Source}}ViewPort.java
main/adapter/in/messaging/{{Source}}ChangeListener.java
main/adapter/out/persistence/{{Source}}ViewPersistenceAdapter.java
main/adapter/out/persistence/repository/{{Source}}ViewJdbcRepository.java
main/adapter/out/persistence/repository/{{Source}}ViewJdbcRepositoryCustom.java
main/adapter/out/persistence/repository/{{Source}}ViewJdbcRepositoryImpl.java
test/application/service/Apply{{Source}}ChangeServiceTest.java
integrationTest/{{Feature}}OutboxIntegrationTest.java
integrationTest/{{Source}}ChangeListenerIntegrationTest.java'

# The audit set (GUIDE §17, accepted: P46), relative to templates/common/audit,
# templates/reactive/audit and templates/servlet/audit: copied only by a slice that audits
# (it needs the messaging set), to the same paths without audit/.
TEMPLATE_COMMON_AUDIT_FILES='main/application/port/out/dto/{{Feature}}AuditView.java
main/application/mapper/{{Feature}}AuditViewMapper.java'

TEMPLATE_REACTIVE_AUDIT_FILES='main/application/port/out/{{Feature}}AuditPort.java
main/adapter/out/messaging/{{Feature}}AuditAdapter.java
integrationTest/{{Feature}}AuditTrailIntegrationTest.java'

TEMPLATE_SERVLET_AUDIT_FILES='main/application/port/out/{{Feature}}AuditPort.java
main/adapter/out/messaging/{{Feature}}AuditAdapter.java
integrationTest/{{Feature}}AuditTrailIntegrationTest.java'

# The analytics service kind (P52), relative to templates/common/analytics: rendered by build-sample.sh
# --analytics-service, to the same paths without analytics/ (the stack's own files come with Tasks 9 and 10).
TEMPLATE_COMMON_ANALYTICS_FILES='resources/analytics/sources.yaml
resources/analytics/allowlists/{{source_service}}.v1.yaml
resources/analytics.properties
resources/db/changelog/analytics-include.yaml
resources/db/changelog/analytics/create-raw-and-report-schemas.sql
resources/db/changelog/analytics/create-raw-{{source_context}}-appointment-table.sql
resources/db/changelog/analytics/create-raw-{{source_context}}-doctor-table.sql
resources/db/changelog/analytics/create-raw-{{source_context}}-cdc-heartbeat-table.sql
resources/db/changelog/analytics/create-report-appointments-per-doctor-day-tables.sql
resources/db/changelog/analytics/enable-row-level-security.sql
resources/db/changelog/analytics/widen-raw-{{source_context}}-doctor-specialty.sql
main/domain/AppointmentsPerDoctorDay.java
main/domain/ReportRange.java
main/application/port/in/dto/response/AppointmentsPerDoctorDayResponseDto.java
main/config/AnalyticsModeCheck.java
test/analytics/SourcesTest.java
test/config/AnalyticsModeCheckTest.java
test/domain/ReportRangeTest.java
test-resources/analytics/init-analytics.sql
integrationTest/AnalyticsSchemaIntegrationTest.java'
# The tenancy set (GUIDE §10, accepted: P51), relative to templates/common/tenancy,
# templates/reactive/tenancy and templates/servlet/tenancy: the ref read example, copied only by a service that serves
# tenants, to the same paths without tenancy/.
TEMPLATE_COMMON_TENANCY_FILES='main/adapter/out/persistence/entity/{{Ref}}Entity.java
main/application/port/out/dto/{{Ref}}View.java
resources/db/changelog/ref/create-{{ref-kebab}}-table.sql
resources/db/changelog/ref/ref-include.yaml'

TEMPLATE_REACTIVE_TENANCY_FILES='main/application/port/out/{{Ref}}ReadPort.java
main/adapter/out/persistence/{{Ref}}PersistenceAdapter.java
main/adapter/out/persistence/repository/{{Ref}}R2dbcRepository.java
integrationTest/{{Ref}}ReadIntegrationTest.java'

TEMPLATE_SERVLET_TENANCY_FILES='main/application/port/out/{{Ref}}ReadPort.java
main/adapter/out/persistence/{{Ref}}PersistenceAdapter.java
main/adapter/out/persistence/repository/{{Ref}}JdbcRepository.java
integrationTest/{{Ref}}ReadIntegrationTest.java'

check_templates() {
  local before=$FAILS d=$S/templates rel hits
  [ -d "$d" ] || { fail templates "$d missing"; return; }
  [ -f "$d/README.md" ] || fail templates "missing README.md"
  while IFS= read -r rel; do
    [ -f "$d/common/$rel" ] || fail templates "missing common/$rel"
  done <<< "$TEMPLATE_COMMON_FILES"
  while IFS= read -r rel; do
    [ -f "$d/reactive/$rel" ] || fail templates "missing reactive/$rel"
  done <<< "$TEMPLATE_REACTIVE_FILES"
  while IFS= read -r rel; do
    [ -f "$d/servlet/$rel" ] || fail templates "missing servlet/$rel"
  done <<< "$TEMPLATE_SERVLET_FILES"
  while IFS= read -r rel; do
    [ -f "$d/common/messaging/$rel" ] || fail templates "missing common/messaging/$rel"
  done <<< "$TEMPLATE_COMMON_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -f "$d/reactive/messaging/$rel" ] || fail templates "missing reactive/messaging/$rel"
  done <<< "$TEMPLATE_REACTIVE_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -f "$d/servlet/messaging/$rel" ] || fail templates "missing servlet/messaging/$rel"
  done <<< "$TEMPLATE_SERVLET_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -f "$d/common/audit/$rel" ] || fail templates "missing common/audit/$rel"
  done <<< "$TEMPLATE_COMMON_AUDIT_FILES"
  while IFS= read -r rel; do
    [ -f "$d/reactive/audit/$rel" ] || fail templates "missing reactive/audit/$rel"
  done <<< "$TEMPLATE_REACTIVE_AUDIT_FILES"
  while IFS= read -r rel; do
    [ -f "$d/servlet/audit/$rel" ] || fail templates "missing servlet/audit/$rel"
  done <<< "$TEMPLATE_SERVLET_AUDIT_FILES"
  while IFS= read -r rel; do
    [ -f "$d/common/analytics/$rel" ] || fail templates "missing common/analytics/$rel"
  done <<< "$TEMPLATE_COMMON_ANALYTICS_FILES"
  # The test copy of the roles script is the original, byte for byte (the integration test runs the copy).
  cmp -s "$S/platform/analytics/compose/init-analytics.sql" "$d/common/analytics/test-resources/analytics/init-analytics.sql" \
    || fail templates "common/analytics/test-resources/analytics/init-analytics.sql $(copy_fault "$d/common/analytics/test-resources/analytics/init-analytics.sql" platform/analytics/compose/init-analytics.sql)"
  # The allowlist copy is the demo allowlist (the golden fixture).
  cmp -s "$S/platform/analytics/tests/golden/allowlist.yaml" "$d/common/analytics/resources/analytics/allowlists/{{source_service}}.v1.yaml" \
    || fail templates "common/analytics allowlist copy $(copy_fault "$d/common/analytics/resources/analytics/allowlists/{{source_service}}.v1.yaml" platform/analytics/tests/golden/allowlist.yaml)"
  while IFS= read -r rel; do
    [ -f "$d/common/tenancy/$rel" ] || fail templates "missing common/tenancy/$rel"
  done <<< "$TEMPLATE_COMMON_TENANCY_FILES"
  while IFS= read -r rel; do
    [ -f "$d/reactive/tenancy/$rel" ] || fail templates "missing reactive/tenancy/$rel"
  done <<< "$TEMPLATE_REACTIVE_TENANCY_FILES"
  while IFS= read -r rel; do
    [ -f "$d/servlet/tenancy/$rel" ] || fail templates "missing servlet/tenancy/$rel"
  done <<< "$TEMPLATE_SERVLET_TENANCY_FILES"
  # Every placeholder a template carries has a value in the sample's values.env (the render fills them from it).
  while IFS= read -r key; do
    grep -q "^$key=" tests/sample/values.env tests/sample/analytics/service.env || fail templates "placeholder {{$key}} has no value in tests/sample/values.env or tests/sample/analytics/service.env"
  done < <(grep -rhoE '\{\{[A-Za-z_-]+\}\}' "$d" 2>/dev/null | tr -d '{}' | sort -u)
  # Every placeholder a template carries, in its path or its text, is in templates/README.md's placeholder
  # table: an agent fills the templates from that table, not from values.env.
  local placeholder_table
  placeholder_table=$(awk '/^## Placeholders$/{f=1;next} /^## /{f=0} f' "$d/README.md" 2>/dev/null)
  while IFS= read -r key; do
    printf '%s\n' "$placeholder_table" | grep -qF "\`{{$key}}\`" \
      || fail templates "placeholder {{$key}} is not in templates/README.md's placeholder table"
  done < <({ find "$d" -type f ! -path "$d/README.md" | sed "s|^$d/||"; find "$d" -type f ! -path "$d/README.md" -exec cat {} +; } 2>/dev/null \
             | grep -oE '\{\{[A-Za-z_-]+\}\}' | tr -d '{}' | sort -u)
  # Audit is opt-in (plan ruling, A3): no plain or messaging template holds an Audit class (the
  # Auditing integration test is the audit columns', not the trail's).
  hits=$(find "$d" -name '*Audit[A-Z]*' ! -path '*/audit/*' 2>/dev/null)
  [ -z "$hits" ] || while IFS= read -r h; do fail templates "$h is an audit template outside audit/ (opt-in, GUIDE §17)"; done <<< "$hits"
  [ ! -d "$d/servlet/functional" ] || fail templates "servlet/functional exists: the servlet stack has no functional router (GUIDE §6)"
  # The create endpoint is idempotent (GUIDE §6, accepted: P44): the controller takes the key.
  for stack in reactive servlet; do
    grep -qF 'IdempotencyKey key' "$d/$stack/main/adapter/in/controller/{{Feature}}Controller.java" 2>/dev/null \
      || fail templates "$stack controller template takes no 'IdempotencyKey key' (GUIDE §6, accepted: P44)"
  done
  grep -qF 'IdempotencyKeyArgumentResolver.from' "$d/reactive/functional/adapter/in/handler/{{Feature}}Handler.java" 2>/dev/null \
    || fail templates "reactive functional handler template does not resolve the key with IdempotencyKeyArgumentResolver.from (GUIDE §6, accepted: P44)"
  # The outbound adapter shows how to add a cache, off by default (GUIDE §9, accepted: P45).
  for stack in reactive servlet; do
    grep -qF 'CachedLookups' "$d/$stack/main/adapter/out/api/{{Remote}}ClientAdapter.java" 2>/dev/null \
      || fail templates "$stack {{Remote}}ClientAdapter.java does not show how to add a cache with CachedLookups (GUIDE §9, accepted: P45)"
  done
  hits=$(grep -rlE 'VitalSign|vitalsign|healthrecord' "$d" 2>/dev/null)
  [ -z "$hits" ] || while IFS= read -r h; do fail templates "example name left in $h"; done <<< "$hits"
  while IFS= read -r j; do
    grep -qF '{{root}}' "$j" || fail templates "no {{root}} placeholder in $j"
  done < <(find "$d" -name '*.java')
  # Changesets (GUIDE §10, accepted: P13, decided: D12): formatted SQL, an id, a rollback, and no
  # IF NOT EXISTS (drift would hide) except on CREATE SCHEMA, which has no shape to drift.
  while IFS= read -r q; do
    head -n 1 "$q" | grep -qx -- '--liquibase formatted sql' || fail templates "$q: first line is not '--liquibase formatted sql'"
    grep -q -- '^--changeset ' "$q" || fail templates "$q: no --changeset line"
    grep -q -- '^--rollback ' "$q" || fail templates "$q: no --rollback line"
    grep -v '^[[:space:]]*--' "$q" | grep -i 'IF NOT EXISTS' | grep -vqi 'CREATE SCHEMA IF NOT EXISTS' && fail templates "$q: IF NOT EXISTS outside CREATE SCHEMA"
  # db/tenancy/ holds the DBA's scripts and test-resources/ the scripts a test runs (the analytics roles script), not changesets.
  done < <(find "$d" "$S/kit/common/src/main/resources/db" "$S/kit/common/messaging/src/main/resources/db" "$S/kit/common/tenancy/src/main/resources/db" -name '*.sql' ! -path '*/db/tenancy/*' ! -path '*/test-resources/*' 2>/dev/null)
  [ $FAILS -eq $before ] && ok templates
}

# --- kit ---------------------------------------------------------------------
# Paths relative to kit/common, kit/reactive and kit/servlet (README.md stays at kit/). common/
# holds only what compiles against neither WebFlux nor servlet APIs (spec §5.3); each stack's
# folder the rest.
KIT_COMMON_FILES='gradle/settings.gradle
gradle/build.gradle
gradle/wrapper/gradle-wrapper.properties
gradle/libs.versions.toml
gradle/spotless.gradle
config/checkstyle/domain-checkstyle.xml
config/otel/collector.yaml
src/main/java/{{rootPath}}/{{Application}}.java
src/main/resources/logback-spring.xml
src/main/resources/application-local.properties
src/main/resources/db/changelog/db.changelog-master.yaml
src/main/resources/db/changelog/create-schema.sql
src/main/resources/db/changelog/create-idempotency-key-table.sql
src/main/java/{{rootPath}}/core/response/ApiResponse.java
src/main/java/{{rootPath}}/core/response/ApiMeta.java
src/main/java/{{rootPath}}/core/response/ProblemDetail.java
src/main/java/{{rootPath}}/core/response/PaginationMeta.java
src/main/java/{{rootPath}}/core/validation/ErrorCode.java
src/main/java/{{rootPath}}/core/validation/PageSizeRule.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyKey.java
src/main/java/{{rootPath}}/core/idempotency/RequestFingerprint.java
src/main/java/{{rootPath}}/core/idempotency/Claim.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyProperties.java
src/main/java/{{rootPath}}/core/cache/CacheSettings.java
src/main/java/{{rootPath}}/core/cache/CacheEntry.java
src/main/java/{{rootPath}}/core/migrate/MigrateMode.java
src/main/java/{{rootPath}}/core/migrate/MigrateProperties.java
src/main/java/{{rootPath}}/core/migrate/MigrateModeEnvironment.java
src/main/java/{{rootPath}}/core/migrate/ChangelogRunner.java
src/main/java/{{rootPath}}/core/migrate/MigrationPlan.java
src/main/java/{{rootPath}}/core/migrate/SingleSchemaMigrationPlan.java
src/main/java/{{rootPath}}/core/migrate/MigrateRunner.java
src/main/java/{{rootPath}}/core/migrate/MigrationStep.java
src/main/java/{{rootPath}}/core/migrate/MigrationSteps.java
src/main/java/{{rootPath}}/core/migrate/MigrateConfig.java
src/main/java/{{rootPath}}/core/migrate/ExportRefusal.java
src/main/java/{{rootPath}}/core/migrate/ExportRefusalConfig.java
src/main/java/{{rootPath}}/core/migrate/NotMigrating.java
src/main/java/{{rootPath}}/core/migrate/RunMode.java
src/main/resources/META-INF/spring.factories
src/test/java/{{rootPath}}/core/migrate/MigrateModeTest.java
src/test/java/{{rootPath}}/core/migrate/MigrateModeEnvironmentTest.java
src/test/java/{{rootPath}}/core/migrate/MigrateRunnerTest.java
src/test/java/{{rootPath}}/core/migrate/MigratePropertiesTest.java
src/test/java/{{rootPath}}/core/migrate/RunModeTest.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyPropertiesTest.java
src/test/java/{{rootPath}}/core/config/TenancyFileTest.java
src/test/java/{{rootPath}}/core/config/ServiceNamesTest.java
src/test/java/{{rootPath}}/core/cache/MutableClock.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyKeyTest.java
src/test/java/{{rootPath}}/core/idempotency/RequestFingerprintTest.java
src/test/java/{{rootPath}}/core/validation/PageSizeRuleTest.java
src/main/java/{{rootPath}}/core/flags/Unreleased.java
src/main/java/{{rootPath}}/core/flags/FlagDocument.java
src/main/java/{{rootPath}}/core/flags/FlagRefreshMetrics.java
src/main/java/{{rootPath}}/core/config/HttpClientProperties.java
src/main/java/{{rootPath}}/core/config/HttpClientPool.java
src/main/java/{{rootPath}}/core/flags/FlagEngine.java
src/main/java/{{rootPath}}/core/flags/TenantFlagProperty.java
src/main/java/{{rootPath}}/core/flags/LocalExpressionStrategy.java
src/main/java/{{rootPath}}/core/flags/LocalOfficeHourStrategy.java
src/main/java/{{rootPath}}/core/flags/LocalServerFilterStrategy.java
src/main/java/{{rootPath}}/core/flags/Ff4jFlagProvider.java
src/main/java/{{rootPath}}/core/flags/FeatureSwitches.java
src/main/java/{{rootPath}}/core/flags/RouteDecision.java
src/main/java/{{rootPath}}/core/flags/RouteGateRule.java
src/main/java/{{rootPath}}/core/flags/UnreleasedApiDocs.java
src/main/java/{{rootPath}}/core/flags/FlagsProperties.java
src/main/java/{{rootPath}}/core/flags/FlagSnapshotUpdater.java
src/main/java/{{rootPath}}/core/flags/FlagRegistration.java
src/main/java/{{rootPath}}/core/flags/FlagRegistrar.java
src/main/java/{{rootPath}}/core/util/exception/AppException.java
src/main/java/{{rootPath}}/core/util/exception/ErrorCodes.java
src/main/java/{{rootPath}}/core/util/PiiMasker.java
src/main/java/{{rootPath}}/core/util/Ids.java
src/main/java/{{rootPath}}/core/filters/MDCKeys.java
src/main/java/{{rootPath}}/core/filters/HeaderNames.java
src/main/java/{{rootPath}}/core/filters/TraceIds.java
src/main/java/{{rootPath}}/core/filters/UserIdBaggage.java
src/main/java/{{rootPath}}/core/config/ClockConfig.java
src/main/java/{{rootPath}}/core/config/ServiceNames.java
src/main/java/{{rootPath}}/core/config/TenancyFile.java
src/main/java/{{rootPath}}/core/config/DatabaseAliasesCondition.java
src/main/java/{{rootPath}}/core/security/Caller.java
src/main/java/{{rootPath}}/core/security/TenantJwtAuthenticationToken.java
src/main/java/{{rootPath}}/core/security/TenantClaimsConverter.java
src/main/java/{{rootPath}}/core/security/KitJwtConverter.java
src/main/java/{{rootPath}}/core/security/CodedAuthenticationException.java
src/main/java/{{rootPath}}/core/security/RolesClaim.java
src/main/java/{{rootPath}}/core/security/RouteTenancy.java
src/main/java/{{rootPath}}/core/base/BaseDomain.java
src/main/java/{{rootPath}}/core/base/BaseEntity.java
src/main/java/{{rootPath}}/core/base/PublishedEntity.java
src/integrationTest/java/{{rootPath}}/integration/security/TestJwts.java
src/integrationTest/java/{{rootPath}}/integration/LiquibaseMigrationTest.java
src/integrationTest/java/{{rootPath}}/integration/LogLines.java
src/integrationTest/java/{{rootPath}}/integration/telemetry/RecordingSpans.java
src/integrationTest/java/{{rootPath}}/integration/TestTraceparents.java
src/integrationTest/java/{{rootPath}}/integration/TestTenancy.java
src/test/java/{{rootPath}}/core/filters/UserIdBaggageTest.java
src/test/java/{{rootPath}}/core/security/SecurityPropertiesTest.java
src/test/java/{{rootPath}}/core/security/RolesClaimTest.java
src/test/java/{{rootPath}}/core/security/CallerTest.java
src/test/java/{{rootPath}}/core/security/TenantClaimsConverterTest.java
src/test/java/{{rootPath}}/core/response/ProblemDetailTest.java
src/test/java/{{rootPath}}/core/flags/FlagEngineTest.java
src/test/java/{{rootPath}}/core/flags/Ff4jFlagProviderTest.java
src/test/java/{{rootPath}}/core/flags/FeatureSwitchesTest.java
src/test/java/{{rootPath}}/core/flags/RouteGateRuleTest.java
src/test/java/{{rootPath}}/core/flags/FlagsPropertiesTest.java
src/test/java/{{rootPath}}/core/flags/FlagDocumentTest.java
src/test/java/{{rootPath}}/core/flags/FlagRefreshMetricsTest.java
src/test/java/{{rootPath}}/core/flags/FlagRegistrationTest.java
src/test/java/{{rootPath}}/core/flags/FlagRegistrarTest.java
src/test/resources/archunit.properties
src/test/resources/flags/features.json
src/test/resources/flags/features-group.json
src/test/resources/flags/properties.json
.github/workflows/ci-cd.yml
Dockerfile'

KIT_REACTIVE_FILES='gradle/service.build.gradle
src/integrationTest/java/{{rootPath}}/integration/migrate/MigrateDeployIntegrationTest.java
gradle/integration-test-suite.gradle
config/checkstyle/checkstyle.xml
src/main/resources/application.properties
src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java
src/main/java/{{rootPath}}/core/filters/IWebFilter.java
src/main/java/{{rootPath}}/core/logging/ContextPropagationConfig.java
src/main/java/{{rootPath}}/core/logging/BaggagePropagationConfig.java
src/main/java/{{rootPath}}/core/security/CallerContextFilter.java
src/main/java/{{rootPath}}/core/config/AuditingConfig.java
src/main/java/{{rootPath}}/core/config/BaggageConfig.java
src/main/java/{{rootPath}}/core/security/SecurityConfig.java
src/main/java/{{rootPath}}/core/security/CallerArgumentResolver.java
src/main/java/{{rootPath}}/core/security/SecurityChainCustomizer.java
src/main/java/{{rootPath}}/core/security/TenantContext.java
src/test/java/{{rootPath}}/core/security/TenantContextTest.java
src/integrationTest/java/{{rootPath}}/integration/security/CallerTenantIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/security/CallerTenantOffIntegrationTest.java
src/main/java/{{rootPath}}/core/security/TokenRevocationCheck.java
src/main/java/{{rootPath}}/core/config/HttpClientConfig.java
src/main/java/{{rootPath}}/core/config/PoolSettingsCheck.java
src/main/java/{{rootPath}}/core/config/DatabaseAliases.java
src/main/java/{{rootPath}}/core/config/PageableConfig.java
src/main/java/{{rootPath}}/core/adapter/in/web/CappedPageableArgumentResolver.java
src/integrationTest/java/{{rootPath}}/integration/PageSizeIntegrationTest.java
src/test/java/{{rootPath}}/core/config/HttpClientConfigTest.java
src/test/java/{{rootPath}}/core/config/PoolSettingsCheckTest.java
src/main/java/{{rootPath}}/core/flags/FeatureFlagsConfig.java
src/main/java/{{rootPath}}/core/flags/ReactiveFlagRefresher.java
src/main/java/{{rootPath}}/core/flags/FeatureGate.java
src/main/java/{{rootPath}}/core/flags/FeatureGateMapping.java
src/test/java/{{rootPath}}/core/flags/ReactiveFlagRefresherTest.java
src/test/java/{{rootPath}}/core/flags/ReactiveFlagRegistrationTest.java
src/test/java/{{rootPath}}/core/flags/FeatureGateTest.java
src/test/java/{{rootPath}}/core/flags/FeatureGateWiringTest.java
src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateApiOnlyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/telemetry/TelemetryExportIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/telemetry/PropagationIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/security/TestSecurityConfig.java
src/integrationTest/java/{{rootPath}}/integration/security/RolesClaimPathIntegrationTest.java
src/main/java/{{rootPath}}/core/base/GenericRepository.java
src/main/java/{{rootPath}}/core/base/GenericRepositoryCustom.java
src/main/java/{{rootPath}}/core/base/BaseRepositoryCustomImpl.java
src/main/java/{{rootPath}}/core/base/DynamicCriteriaBuilder.java
src/test/java/{{rootPath}}/ArchitectureTest.java
src/integrationTest/java/{{rootPath}}/integration/AbstractIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/DatabaseUnavailableIntegrationTest.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyPort.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyStore.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyKeyArgumentResolver.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyWebConfig.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyConfig.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyKeyExpiry.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyRouteCheck.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyKeyArgumentResolverTest.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyRouteCheckTest.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeRoute.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeService.java
src/main/java/{{rootPath}}/core/cache/ReactiveCachedLookup.java
src/main/java/{{rootPath}}/core/cache/ReactiveCachedLookups.java
src/main/java/{{rootPath}}/core/cache/TransientErrors.java
src/test/java/{{rootPath}}/core/cache/ReactiveCachedLookupTest.java
src/test/java/{{rootPath}}/core/cache/ReactiveCachedLookupsTest.java
docker-compose.yml'

KIT_SERVLET_FILES='gradle/service.build.gradle
src/integrationTest/java/{{rootPath}}/integration/migrate/MigrateDeployIntegrationTest.java
gradle/integration-test-suite.gradle
config/checkstyle/checkstyle.xml
src/main/resources/application.properties
src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java
src/main/java/{{rootPath}}/core/adapter/in/web/LastResortErrorHandler.java
src/main/java/{{rootPath}}/core/filters/IWebFilter.java
src/main/java/{{rootPath}}/core/security/CallerContextFilter.java
src/main/java/{{rootPath}}/core/security/CallerBaggageFilter.java
src/main/java/{{rootPath}}/core/security/SecurityConfig.java
src/main/java/{{rootPath}}/core/security/CallerArgumentResolver.java
src/main/java/{{rootPath}}/core/security/SecurityChainCustomizer.java
src/main/java/{{rootPath}}/core/security/TenantContext.java
src/test/java/{{rootPath}}/core/security/TenantContextTest.java
src/integrationTest/java/{{rootPath}}/integration/security/CallerTenantIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/security/CallerTenantOffIntegrationTest.java
src/main/java/{{rootPath}}/core/security/TokenRevocationCheck.java
src/main/java/{{rootPath}}/core/security/RouteRoleCheck.java
src/main/java/{{rootPath}}/core/security/SecurityErrorWriter.java
src/main/java/{{rootPath}}/core/config/AuditingConfig.java
src/main/java/{{rootPath}}/core/config/BaggageConfig.java
src/main/java/{{rootPath}}/core/config/HttpClientConfig.java
src/main/java/{{rootPath}}/core/config/PoolSettingsCheck.java
src/main/java/{{rootPath}}/core/config/DatabaseAliases.java
src/main/java/{{rootPath}}/core/config/PageSizeConfig.java
src/main/java/{{rootPath}}/core/adapter/in/web/PageSizeInterceptor.java
src/integrationTest/java/{{rootPath}}/integration/PageSizeIntegrationTest.java
src/test/java/{{rootPath}}/core/config/HttpClientConfigTest.java
src/test/java/{{rootPath}}/core/config/PoolSettingsCheckTest.java
src/main/java/{{rootPath}}/core/flags/FeatureFlagsConfig.java
src/main/java/{{rootPath}}/core/flags/ServletFlagRefresher.java
src/main/java/{{rootPath}}/core/flags/FeatureGateInterceptor.java
src/main/java/{{rootPath}}/core/flags/FeatureGateMapping.java
src/test/java/{{rootPath}}/core/flags/ServletFlagRefresherTest.java
src/test/java/{{rootPath}}/core/flags/ServletFlagRegistrationTest.java
src/test/java/{{rootPath}}/core/flags/FeatureGateWiringTest.java
src/integrationTest/java/{{rootPath}}/integration/flags/FeatureGateIntegrationTest.java
src/main/java/{{rootPath}}/core/base/GenericRepository.java
src/main/java/{{rootPath}}/core/base/GenericRepositoryCustom.java
src/main/java/{{rootPath}}/core/base/OwnedRepository.java
src/main/java/{{rootPath}}/core/base/OwnedRepositoryCustom.java
src/main/java/{{rootPath}}/core/base/BaseRepositoryCustomImpl.java
src/main/java/{{rootPath}}/core/base/OwnedRepositoryCustomImpl.java
src/main/java/{{rootPath}}/core/base/DynamicCriteriaBuilder.java
src/test/java/{{rootPath}}/core/base/DynamicCriteriaBuilderTest.java
src/integrationTest/java/{{rootPath}}/integration/base/BaseRepositoryIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/telemetry/TelemetryExportIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/telemetry/PropagationIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/security/TestSecurityConfig.java
src/integrationTest/java/{{rootPath}}/integration/security/RolesClaimPathIntegrationTest.java
src/test/java/{{rootPath}}/ArchitectureTest.java
src/integrationTest/java/{{rootPath}}/integration/AbstractIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/DatabaseUnavailableIntegrationTest.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyPort.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyStore.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyKeyArgumentResolver.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyWebConfig.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyConfig.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyKeyExpiry.java
src/main/java/{{rootPath}}/core/idempotency/IdempotencyRouteCheck.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyKeyArgumentResolverTest.java
src/test/java/{{rootPath}}/core/idempotency/IdempotencyRouteCheckTest.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeRoute.java
src/integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeService.java
src/main/java/{{rootPath}}/core/cache/CachedLookup.java
src/main/java/{{rootPath}}/core/cache/CachedLookups.java
src/main/java/{{rootPath}}/core/cache/TransientErrors.java
src/test/java/{{rootPath}}/core/cache/CachedLookupTest.java
src/test/java/{{rootPath}}/core/cache/CachedLookupsTest.java
docker-compose.yml'

# The messaging layer (GUIDE §16, accepted: P50), relative to kit/common/messaging,
# kit/reactive/messaging and kit/servlet/messaging: copied only by a service that publishes or
# consumes, to the same paths without messaging/.
KIT_COMMON_MESSAGING_FILES='gradle/messaging.gradle
src/main/resources/messaging.properties
src/main/resources/db/changelog/create-outbox-event-table.sql
src/main/java/{{rootPath}}/core/messaging/ChangeType.java
src/main/java/{{rootPath}}/core/messaging/TopicName.java
src/main/java/{{rootPath}}/core/messaging/EventEnvelope.java
src/main/java/{{rootPath}}/core/messaging/InvalidEventException.java
src/main/java/{{rootPath}}/core/messaging/CloudEventHeaders.java
src/main/java/{{rootPath}}/core/messaging/OutboxEvent.java
src/main/java/{{rootPath}}/core/messaging/OutboxEventFactory.java
src/main/java/{{rootPath}}/core/messaging/OutboxRow.java
src/main/java/{{rootPath}}/core/messaging/Backlog.java
src/main/java/{{rootPath}}/core/messaging/RoundResult.java
src/main/java/{{rootPath}}/core/messaging/MessagingProperties.java
src/main/java/{{rootPath}}/core/messaging/TransientFailures.java
src/main/java/{{rootPath}}/core/messaging/ViewSql.java
src/main/java/{{rootPath}}/core/messaging/TraceContextCodec.java
src/main/java/{{rootPath}}/core/messaging/OutboxSender.java
src/main/java/{{rootPath}}/core/messaging/OutboxMetrics.java
src/main/java/{{rootPath}}/core/messaging/DeadLetters.java
src/main/java/{{rootPath}}/core/messaging/EventKey.java
src/main/java/{{rootPath}}/core/messaging/MissingTenantException.java
src/main/java/{{rootPath}}/core/messaging/RepublishTenants.java
src/main/java/{{rootPath}}/core/messaging/MessagingErrorConfig.java
src/main/java/{{rootPath}}/core/messaging/ListenersOffWhenRepublishing.java
src/test/java/{{rootPath}}/core/messaging/ChangeTypeTest.java
src/test/java/{{rootPath}}/core/messaging/TopicNameTest.java
src/test/java/{{rootPath}}/core/messaging/EventEnvelopeTest.java
src/test/java/{{rootPath}}/core/messaging/OutboxEventFactoryTest.java
src/test/java/{{rootPath}}/core/messaging/MessagingPropertiesTest.java
src/test/java/{{rootPath}}/core/messaging/TransientFailuresTest.java
src/test/java/{{rootPath}}/core/messaging/ViewSqlTest.java
src/test/java/{{rootPath}}/core/messaging/OutboxMetricsTest.java
src/test/java/{{rootPath}}/core/messaging/DeadLettersTest.java
src/test/java/{{rootPath}}/core/messaging/EventKeyTest.java
src/main/java/{{rootPath}}/core/audit/AuditSecret.java
src/main/java/{{rootPath}}/core/audit/AuditSubject.java
src/main/java/{{rootPath}}/core/audit/AuditAction.java
src/main/java/{{rootPath}}/core/audit/AuditActorType.java
src/main/java/{{rootPath}}/core/audit/AuditActor.java
src/main/java/{{rootPath}}/core/audit/AuditTrace.java
src/main/java/{{rootPath}}/core/audit/FieldChange.java
src/main/java/{{rootPath}}/core/audit/AuditDiff.java
src/main/java/{{rootPath}}/core/audit/AuditEvent.java
src/main/java/{{rootPath}}/core/audit/AuditEventFactory.java
src/main/java/{{rootPath}}/core/audit/AuditProperties.java
src/test/java/{{rootPath}}/core/audit/AuditDiffTest.java
src/test/java/{{rootPath}}/core/audit/AuditActionTest.java
src/test/java/{{rootPath}}/core/audit/AuditEventFactoryTest.java
src/test/java/{{rootPath}}/core/audit/AuditEventContractTest.java
src/test/resources/audit/audit-event-v1.json'

# The stack's messaging pieces: the writer, the relay and their configuration, the Kafka test base.
KIT_REACTIVE_MESSAGING_FILES='src/main/java/{{rootPath}}/core/messaging/MessagingConfig.java
src/main/java/{{rootPath}}/core/messaging/OutboxRelays.java
src/main/java/{{rootPath}}/core/audit/AuditOutbox.java
src/main/java/{{rootPath}}/core/audit/AuditJob.java
src/main/java/{{rootPath}}/core/audit/AuditConfig.java
src/main/java/{{rootPath}}/core/audit/AuditStartupCheck.java
src/test/java/{{rootPath}}/core/audit/AuditStartupCheckTest.java
src/integrationTest/java/{{rootPath}}/integration/audit/AuditOutboxIntegrationTest.java
src/main/java/{{rootPath}}/core/messaging/OutboxWriter.java
src/main/java/{{rootPath}}/core/messaging/OutboxStore.java
src/main/java/{{rootPath}}/core/messaging/RelayLock.java
src/main/java/{{rootPath}}/core/messaging/OutboxRelay.java
src/main/java/{{rootPath}}/core/messaging/Republisher.java
src/main/java/{{rootPath}}/core/messaging/RepublishRunner.java
src/test/java/{{rootPath}}/core/messaging/RepublishRunnerTest.java
src/test/java/{{rootPath}}/core/messaging/RelayLockTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/AbstractMessagingIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxWriterIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxStoreIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/RelayLockIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxRelayIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/KafkaOutageIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ProbeViewListener.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ListenerIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ListenerErrorsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/RepublishIntegrationTest.java'

KIT_SERVLET_MESSAGING_FILES='src/main/java/{{rootPath}}/core/messaging/MessagingConfig.java
src/main/java/{{rootPath}}/core/messaging/OutboxRelays.java
src/main/java/{{rootPath}}/core/audit/AuditOutbox.java
src/main/java/{{rootPath}}/core/audit/AuditJob.java
src/main/java/{{rootPath}}/core/audit/AuditConfig.java
src/main/java/{{rootPath}}/core/audit/AuditStartupCheck.java
src/test/java/{{rootPath}}/core/audit/AuditStartupCheckTest.java
src/integrationTest/java/{{rootPath}}/integration/audit/AuditOutboxIntegrationTest.java
src/main/java/{{rootPath}}/core/messaging/OutboxWriter.java
src/main/java/{{rootPath}}/core/messaging/OutboxStore.java
src/main/java/{{rootPath}}/core/messaging/RelayLock.java
src/main/java/{{rootPath}}/core/messaging/OutboxRelay.java
src/main/java/{{rootPath}}/core/messaging/Republisher.java
src/main/java/{{rootPath}}/core/messaging/RepublishRunner.java
src/test/java/{{rootPath}}/core/messaging/RepublishRunnerTest.java
src/test/java/{{rootPath}}/core/messaging/RelayLockTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/AbstractMessagingIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxWriterIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxStoreIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/RelayLockIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/OutboxRelayIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/KafkaOutageIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ProbeViewListener.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ListenerIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/ListenerErrorsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/messaging/RepublishIntegrationTest.java'

# The tenancy layer (P51), relative to kit/common/tenancy, kit/reactive/tenancy and kit/servlet/tenancy:
# copied only by a service that serves tenants, to the same paths without tenancy/. REMOVES and
# REPLACES list the kit files the layer deletes or overwrites; they are not copied.
KIT_COMMON_TENANCY_FILES='REMOVES
REPLACES
gradle/tenancy.gradle
src/main/resources/tenancy.properties
src/integrationTest/resources/application-integration.properties
src/test/resources/tenancy/platform.tenant.v1.schema.json
src/test/resources/tenancy/platform.tenant-migration.v1.schema.json
src/test/resources/tenancy/platform.tenant-command.v1.schema.json
src/test/resources/tenancy/platform.tenant-command-result.v1.schema.json
src/test/resources/tenancy/no-tenants.json
src/test/resources/tenancy/examples/tenant-active.json
src/test/resources/tenancy/examples/tenant-removed.json
src/test/resources/tenancy/examples/migration-succeeded.json
src/test/resources/tenancy/examples/migration-failed.json
src/test/resources/tenancy/examples/command-export.json
src/test/resources/tenancy/examples/result-export-succeeded.json
src/test/resources/tenancy/examples/result-export-failed.json
src/main/java/{{rootPath}}/core/tenancy/TenancyProperties.java
src/main/java/{{rootPath}}/core/tenancy/TenantRoutes.java
src/main/java/{{rootPath}}/core/tenancy/TenancyConfig.java
src/main/java/{{rootPath}}/core/tenancy/TenantRecord.java
src/main/java/{{rootPath}}/core/tenancy/TenantStatus.java
src/main/java/{{rootPath}}/core/tenancy/TenantMode.java
src/main/java/{{rootPath}}/core/tenancy/InvalidTenantRecordException.java
src/main/java/{{rootPath}}/core/tenancy/RemovedTenantException.java
src/main/java/{{rootPath}}/core/tenancy/TenantKeyMismatchException.java
src/main/java/{{rootPath}}/core/tenancy/TenantDirectory.java
src/main/java/{{rootPath}}/core/tenancy/TenantSource.java
src/main/java/{{rootPath}}/core/tenancy/KafkaTenantSource.java
src/main/java/{{rootPath}}/core/tenancy/FileTenantSource.java
src/main/java/{{rootPath}}/core/tenancy/TenantDirectoryHealth.java
src/main/java/{{rootPath}}/core/tenancy/TenantNames.java
src/main/java/{{rootPath}}/core/tenancy/TenantAdmission.java
src/main/java/{{rootPath}}/core/tenancy/TenantIssuers.java
src/main/java/{{rootPath}}/core/tenancy/TenantObservationFilter.java
src/main/java/{{rootPath}}/core/tenancy/TenantSql.java
src/main/java/{{rootPath}}/core/tenancy/TenantDatabase.java
src/main/java/{{rootPath}}/core/tenancy/TenantSchemaMigrator.java
src/main/java/{{rootPath}}/core/tenancy/TenantMigrationPlan.java
src/main/java/{{rootPath}}/core/tenancy/TenantMigrationReporter.java
src/main/java/{{rootPath}}/core/tenancy/MigrationResult.java
src/main/java/{{rootPath}}/core/tenancy/TenancyStartupCheck.java
src/main/java/{{rootPath}}/core/tenancy/ExportDestination.java
src/main/java/{{rootPath}}/core/tenancy/TenantExporter.java
src/main/java/{{rootPath}}/core/tenancy/ExportRunner.java
src/main/java/{{rootPath}}/core/tenancy/TenantCommandListener.java
src/main/java/{{rootPath}}/core/tenancy/TenantRecordInterceptor.java
src/main/java/{{rootPath}}/core/tenancy/TenantListenerFactories.java
src/main/java/{{rootPath}}/core/tenancy/DirectoryRepublishTenants.java
src/main/java/{{rootPath}}/core/tenancy/TenantCommandResult.java
src/main/java/{{rootPath}}/core/tenancy/TenantExportConfig.java
src/main/resources/db/changelog/tenant/db.changelog-tenant.yaml
src/main/resources/db/changelog/ref/db.changelog-ref.yaml
src/main/resources/db/changelog/platform/db.changelog-platform.yaml
src/main/resources/db/changelog/platform/create-outbox-event-table.sql
src/main/resources/db/changelog/platform/create-idempotency-key-table.sql
src/integrationTest/java/{{rootPath}}/integration/TestTenancy.java
src/integrationTest/java/{{rootPath}}/integration/TenantChangelogMigrationTest.java
src/integrationTest/resources/db/changelog/tenant-test/db.changelog-tenant-test.yaml
src/integrationTest/resources/db/changelog/tenant-test/create-migrate-probe-table.sql
src/integrationTest/resources/tenancy/test-tenants.json
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenancySql.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateScaleIntegrationTest.java
src/main/resources/db/tenancy/bootstrap.sql
src/test/resources/tenancy/provision-tenant.sql
src/test/java/{{rootPath}}/core/tenancy/TenantEventSchemasTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantRoutesTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantRecordTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantDirectoryTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantNamesTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantSqlTest.java
src/test/java/{{rootPath}}/core/tenancy/FileTenantSourceTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantAdmissionTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantIssuersTest.java
src/test/java/{{rootPath}}/core/tenancy/MigrationResultTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantMigrationReporterTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantMigrationPlanTest.java
src/test/java/{{rootPath}}/core/tenancy/TenancyStartupCheckTest.java
src/test/java/{{rootPath}}/core/tenancy/ExportDestinationTest.java
src/test/java/{{rootPath}}/core/tenancy/ExportRunnerTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantExportConfigTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantCommandListenerTest.java'

KIT_REACTIVE_TENANCY_FILES='src/main/java/{{rootPath}}/core/tenancy/TenantR2dbcTransactionManager.java
src/test/java/{{rootPath}}/core/tenancy/BoundTenant.java
src/main/java/{{rootPath}}/core/tenancy/TenantRoutingConnectionFactory.java
src/main/java/{{rootPath}}/core/tenancy/TenantDatabases.java
src/main/java/{{rootPath}}/core/tenancy/TenancyDataConfig.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/AbstractTenancyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantTransactionIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantPoolsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RouteTenancyCheckIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/DatabaseRolesIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/KafkaTenantSourceIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantRegistryReadinessIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantAdmissionIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RlsIsolationIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantMetricsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantProbeRoute.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RealmIssuerIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateTenantsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateWatchIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateRun.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantExportIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/PlatformRlsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantIdempotencyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantIdempotencyScopeIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantMessagingIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantDirectoryCatchUpIntegrationTest.java
src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionFilter.java
src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionConfig.java
src/main/java/{{rootPath}}/core/tenancy/TenantIssuerResolver.java
src/test/java/{{rootPath}}/TenancyArchitectureTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantIssuerResolverTest.java'

KIT_SERVLET_TENANCY_FILES='src/main/java/{{rootPath}}/core/tenancy/TenantJdbcTransactionManager.java
src/test/java/{{rootPath}}/core/tenancy/BoundTenant.java
src/main/java/{{rootPath}}/core/tenancy/TenantRoutingDataSource.java
src/main/java/{{rootPath}}/core/tenancy/TenantDatabases.java
src/main/java/{{rootPath}}/core/tenancy/TenancyDataConfig.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/AbstractTenancyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantTransactionIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantPoolsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RouteTenancyCheckIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/DatabaseRolesIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/KafkaTenantSourceIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantRegistryReadinessIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantAdmissionIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RlsIsolationIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantMetricsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantProbeRoute.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/RealmIssuerIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateTenantsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateWatchIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateRun.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantExportIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/PlatformRlsIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantIdempotencyIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantIdempotencyScopeIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantMessagingIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/tenancy/TenantDirectoryCatchUpIntegrationTest.java
src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionFilter.java
src/main/java/{{rootPath}}/core/tenancy/TenantAdmissionConfig.java
src/main/java/{{rootPath}}/core/tenancy/TenantIssuerResolver.java
src/main/java/{{rootPath}}/core/tenancy/TenantContextAccessor.java
src/test/java/{{rootPath}}/TenancyArchitectureTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantIssuerResolverTest.java
src/test/java/{{rootPath}}/core/tenancy/TenantContextAccessorTest.java'

# The analytics layer (P52), relative to kit/common/analytics: copied only by a service that publishes
# to analytics, without the analytics/ prefix (identifying-columns.txt goes to src/test/resources/analytics/).
KIT_COMMON_ANALYTICS_FILES='gradle/analytics.gradle
identifying-columns.txt
src/main/java/{{rootPath}}/core/analytics/Allowlist.java
src/main/java/{{rootPath}}/core/analytics/CdcSettings.java
src/main/java/{{rootPath}}/core/analytics/CdcPublication.java
src/main/java/{{rootPath}}/core/analytics/CdcMigrationStep.java
src/main/java/{{rootPath}}/core/analytics/CdcConfig.java
src/main/resources/analytics.properties
src/main/resources/db/analytics/bootstrap-analytics.sql
src/main/resources/db/changelog/platform/create-platform-schema.sql
src/main/resources/db/changelog/platform/create-cdc-heartbeat-table.sql
src/main/resources/db/changelog/platform/enable-cdc-heartbeat-row-level-security.sql
src/integrationTest/java/{{rootPath}}/integration/analytics/CdcPublicationIntegrationTest.java
src/integrationTest/java/{{rootPath}}/integration/analytics/CdcMigrationStepIntegrationTest.java
src/test/java/{{rootPath}}/core/analytics/ChangelogSchema.java
src/test/java/{{rootPath}}/core/analytics/ChangelogSchemaTest.java
src/test/java/{{rootPath}}/core/analytics/CdcSettingsTest.java
src/test/java/{{rootPath}}/core/analytics/AllowlistTest.java
src/test/java/{{rootPath}}/core/analytics/AnalyticsAllowlistTest.java
tenancy/src/integrationTest/java/{{rootPath}}/integration/tenancy/MigrateAnalyticsTenancyIntegrationTest.java'

# A stack type in common/ means a file that one stack cannot compile.
STACK_TYPES='reactor\.core|web\.reactive|r2dbc|R2dbc|jakarta\.servlet|web\.servlet|JdbcClient|JdbcAggregateTemplate|RestClient|web\.server|http\.server\.reactive|Reactive[A-Z]|web\.filter|data\.jdbc'

check_kit() {
  local before=$FAILS d=$S/kit c=$S/kit/common r=$S/kit/reactive sv=$S/kit/servlet rel base hits stack
  [ -d "$d" ] || { fail kit "$d missing"; return; }
  [ -f "$d/README.md" ] || fail kit "missing README.md"
  while IFS= read -r rel; do
    [ -f "$c/$rel" ] || fail kit "missing common/$rel"
  done <<< "$KIT_COMMON_FILES"
  while IFS= read -r rel; do
    [ -f "$r/$rel" ] || fail kit "missing reactive/$rel"
  done <<< "$KIT_REACTIVE_FILES"
  while IFS= read -r rel; do
    [ -f "$sv/$rel" ] || fail kit "missing servlet/$rel"
  done <<< "$KIT_SERVLET_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$c/messaging/$rel" ] || fail kit "missing common/messaging/$rel"
  done <<< "$KIT_COMMON_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$r/messaging/$rel" ] || fail kit "missing reactive/messaging/$rel"
  done <<< "$KIT_REACTIVE_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$sv/messaging/$rel" ] || fail kit "missing servlet/messaging/$rel"
  done <<< "$KIT_SERVLET_MESSAGING_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$c/tenancy/$rel" ] || fail kit "missing common/tenancy/$rel"
  done <<< "$KIT_COMMON_TENANCY_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$r/tenancy/$rel" ] || fail kit "missing reactive/tenancy/$rel"
  done <<< "$KIT_REACTIVE_TENANCY_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$sv/tenancy/$rel" ] || fail kit "missing servlet/tenancy/$rel"
  done <<< "$KIT_SERVLET_TENANCY_FILES"
  while IFS= read -r rel; do
    [ -z "$rel" ] || [ -f "$c/analytics/$rel" ] || fail kit "missing common/analytics/$rel"
  done <<< "$KIT_COMMON_ANALYTICS_FILES"
  for stack_dir in "$r" "$sv"; do
    [ -f "$stack_dir/analytics/src/integrationTest/java/{{rootPath}}/integration/analytics/MigrateAnalyticsIntegrationTest.java" ] \
      || fail kit "missing ${stack_dir##*/}/analytics/.../MigrateAnalyticsIntegrationTest.java"
  done
  # A path in REMOVES or REPLACES is a kit file the layer deletes or overwrites: it must exist (a stale
  # entry would delete or overwrite nothing, and the layer would think it had). Tenancy implies messaging,
  # so a messaging layer file counts (the outbox changeset).
  for list in REMOVES REPLACES; do
    [ -f "$c/tenancy/$list" ] || continue
    while IFS= read -r rel; do
      case $rel in ''|\#*) continue ;; esac
      [ -f "$c/$rel" ] || [ -f "$r/$rel" ] || [ -f "$sv/$rel" ] || [ -f "$c/messaging/$rel" ] \
        || [ -f "$r/messaging/$rel" ] || [ -f "$sv/messaging/$rel" ] || fail kit "tenancy/$list names $rel, which is no kit file"
    done < "$c/tenancy/$list"
  done
  # common/ is laid down under every stack, so it holds nothing stack-specific. The catalog
  # (*.toml) names libraries, not code, and READMEs may name the stacks.
  hits=$(find "$c" "$S/templates/common" -type f ! -name '*.toml' ! -name '*.md' \
           ! -path '*/build/*' ! -path '*/.gradle/*' -print0 2>/dev/null | xargs -0 grep -nE "$STACK_TYPES" 2>/dev/null \
           | grep -vE '/(TenantDatabase|TestTenancy|TenancySql)\.java:[0-9]+:.*r2dbc|/tenancy\.properties:[0-9]+:.*r2dbc-url')   # a database alias names both stacks' URLs (P51)
  [ -z "$hits" ] || while IFS= read -r h; do fail kit "stack type in common/: $h"; done <<< "$hits"
  for base in "$c/src/main/java/{{rootPath}}/core/base" "$r/src/main/java/{{rootPath}}/core/base" "$sv/src/main/java/{{rootPath}}/core/base"; do
    [ -d "$base" ] || continue
    hits=$(grep -rnE 'updateByFilter|BaseService|BaseController|BasePersistenceAdapter|BaseUseCase|BasePersistencePort' "$base")
    [ -z "$hits" ] || while IFS= read -r h; do fail kit "banned base type/method: $h"; done <<< "$hits"
  done
  for stack in reactive servlet; do
    grep -q 'findLiveById' "$d/$stack/src/main/java/{{rootPath}}/core/base/BaseRepositoryCustomImpl.java" 2>/dev/null \
      || fail kit "$stack BaseRepositoryCustomImpl.java does not define findLiveById"
  done
  grep -q '^archRule.failOnEmptyShould=false' "$c/src/test/resources/archunit.properties" 2>/dev/null \
    || fail kit "archunit.properties does not allow empty rules (day-one build would fail)"
  grep -q 'CREATE SCHEMA IF NOT EXISTS' "$c/src/main/resources/db/changelog/create-schema.sql" 2>/dev/null \
    || fail kit "create-schema.sql does not create the schema"
  grep -q '^elioo.audit.enabled=false' "$c/messaging/src/main/resources/messaging.properties" 2>/dev/null \
    || fail kit "messaging.properties does not set elioo.audit.enabled=false (audit is off until a service turns it on)"
  grep -q 'create-schema.sql' "$c/src/main/resources/db/changelog/db.changelog-master.yaml" 2>/dev/null \
    || fail kit "db.changelog-master.yaml does not include create-schema.sql"
  for stack in reactive servlet; do
    grep -q 'integrationTestImplementation.extendsFrom implementation' "$d/$stack/gradle/integration-test-suite.gradle" 2>/dev/null \
      || fail kit "$stack integrationTest suite does not see the service's implementation dependencies"
    grep -q 'jacocoExcludes' "$d/$stack/gradle/service.build.gradle" 2>/dev/null \
      || fail kit "$stack JaCoCo has no exclusions (config, dto, entity, core/base, core/util)"
  done
  for stack in reactive servlet; do
    ! grep -q 'basePackages' "$d/$stack/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java" 2>/dev/null \
      || fail kit "$stack GlobalExceptionHandler sets basePackages: routing errors (no handler) never reach it"
  done
  hits=$(grep -rn 'getDeclaredField' "$c/src/main/java" "$r/src/main/java" "$sv/src/main/java" 2>/dev/null)
  [ -z "$hits" ] || while IFS= read -r h; do fail kit "getDeclaredField misses inherited fields: $h"; done <<< "$hits"
  ! grep -qE "^include 'shared:" "$c/gradle/settings.gradle" 2>/dev/null \
    || fail kit "settings.gradle includes shared: modules that a new project does not have (Gradle 9 refuses)"
  # No default profile (decided: D4): a production start that forgets SPRING_PROFILES_ACTIVE would
  # load application-local.properties, whose mock audience quietly satisfies the startup check.
  for stack in reactive servlet; do
    ! grep -qE '^spring\.profiles\.active=' "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
      || fail kit "$stack application.properties sets a default active profile; profiles come only from SPRING_PROFILES_ACTIVE"
  done
  # Servlet (spec §5.4, §5.4a): requests on virtual threads; every pool sized on purpose.
  grep -qx 'spring.threads.virtual.enabled=true' "$sv/src/main/resources/application.properties" 2>/dev/null \
    || fail kit "servlet application.properties does not set spring.threads.virtual.enabled=true"
  grep -qE '^spring\.datasource\.hikari\.maximum-pool-size=\$\{DB_POOL_MAX_SIZE:[0-9]+\}$' "$sv/src/main/resources/application.properties" 2>/dev/null \
    || fail kit "servlet application.properties does not set spring.datasource.hikari.maximum-pool-size from DB_POOL_MAX_SIZE with a default"
  # Reactive: the R2DBC pool is sized on purpose too, and r2dbc-pool waits forever without a wait limit.
  grep -qE '^spring\.r2dbc\.pool\.max-size=\$\{DB_POOL_MAX_SIZE:[0-9]+\}$' "$r/src/main/resources/application.properties" 2>/dev/null \
    || fail kit "reactive application.properties does not set spring.r2dbc.pool.max-size from DB_POOL_MAX_SIZE with a default"
  grep -qE '^spring\.r2dbc\.pool\.max-acquire-time=\$\{[A-Z_]+:[0-9a-z]+\}$' "$r/src/main/resources/application.properties" 2>/dev/null \
    || fail kit "reactive application.properties does not set spring.r2dbc.pool.max-acquire-time from an environment variable with a default"
  local prop
  for stack in reactive servlet; do
    for prop in max-connections pending-acquire-max-count connect-timeout response-timeout; do
      grep -qE "^elioo\.http-client\.$prop=\\\$\{HTTP_CLIENT_[A-Z_]+:[0-9a-z]+\}\$" "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
        || fail kit "$stack application.properties does not set elioo.http-client.$prop from an environment variable with a default"
    done
  done
  # Page size cap (P39): the resolver's own cap is the second net behind PageSizeRule.
  grep -q '^spring.data.web.pageable.max-page-size=100$' "$sv/src/main/resources/application.properties" 2>/dev/null \
    || fail kit "servlet application.properties does not set spring.data.web.pageable.max-page-size=100"
  # Idempotency-Key (P44): keys expire after a stated TTL, deleted on a stated interval.
  for stack in reactive servlet; do
    grep -qx 'elioo.idempotency.ttl=${IDEMPOTENCY_TTL:24h}' "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
      || fail kit "$stack application.properties does not set elioo.idempotency.ttl from IDEMPOTENCY_TTL with default 24h"
    grep -qx 'elioo.idempotency.cleanup-interval=${IDEMPOTENCY_CLEANUP_INTERVAL:10m}' "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
      || fail kit "$stack application.properties does not set elioo.idempotency.cleanup-interval from IDEMPOTENCY_CLEANUP_INTERVAL with default 10m"
  done
  # Feature flags (P41): a service runs without an ff4j server unless its environment says so.
  for stack in reactive servlet; do
    # shellcheck disable=SC2016 # the property line holds a literal ${...}
    grep -qx 'elioo.flags.enabled=${FLAGS_ENABLED:false}' "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
      || fail kit "$stack application.properties does not set elioo.flags.enabled from FLAGS_ENABLED with default false"
  done
  # userId as W3C baggage (P42): a remote field (every outbound call) and a correlation field (the
  # MDC), never a tag field (userId is no span attribute).
  for stack in reactive servlet; do
    for prop in 'management.tracing.baggage.remote-fields=userId' 'management.tracing.baggage.correlation.fields=userId'; do
      grep -qxF "$prop" "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
        || fail kit "$stack application.properties does not set $prop"
    done
    ! grep -qE '^management\.tracing\.baggage\.tag-fields' "$d/$stack/src/main/resources/application.properties" 2>/dev/null \
      || fail kit "$stack application.properties sets management.tracing.baggage.tag-fields: userId is never a span attribute"
  done
  # Telemetry (P43): OpenTelemetry with OTLP export, never Zipkin or Brave, in the kit, the
  # templates and the guide alike.
  hits=$(grep -rniE 'zipkin|brave' "$d" "$S/templates" "$S/guide" --exclude-dir=build --exclude-dir=.gradle 2>/dev/null)
  [ -z "$hits" ] || while IFS= read -r h; do fail kit "Zipkin/Brave is gone (P43, OTLP): $h"; done <<< "$hits"
  # The local Collector and development backend (P43) run pinned images: a moving tag (:latest, or
  # none) changes what --up proves without a change in the repository.
  for stack in reactive servlet; do
    hits=$(grep -nE '^[[:space:]]*image:[[:space:]]*"?(otel|grafana)/' "$d/$stack/docker-compose.yml" 2>/dev/null \
             | grep -vE 'image:[[:space:]]*"?[^[:space:]":]+:[0-9][^[:space:]"]*"?[[:space:]]*(#.*)?$')
    [ -z "$hits" ] || while IFS= read -r h; do fail kit "$stack docker-compose.yml: an otel/ or grafana/ image has no exact version tag (:latest or none): $h"; done <<< "$hits"
  done
  # Every kit file, in every folder (common/, reactive/, servlet/), is named by a row of
  # kit/README.md "What goes where": a file the table misses is never copied, and a new project is
  # red on day one (archunit.properties, the core/ tests).
  uncovered=$(python3 - "$d" <<'PYEOF'
import os, re, sys
d = sys.argv[1]
text = open(os.path.join(d, "README.md")).read()
table = text.split("## What goes where", 1)[1].split("\n## ", 1)[0]
pats = []
for line in table.splitlines():
    if not line.startswith("| `"):
        continue
    first = line.split("|")[1]
    for glob in re.findall(r"`([^`]+)`", first):
        rx = re.escape(glob).replace(r"\*\*", ".*").replace(r"\*", "[^/]*")
        pats.append(re.compile(rx + "$"))
for root, dirs, files in os.walk(d):
    dirs[:] = [x for x in dirs if x not in ("build", ".gradle", "bin")]
    for f in files:
        rel = os.path.relpath(os.path.join(root, f), d)
        if rel != "README.md" and not any(p.match(rel) for p in pats):
            print(rel)
PYEOF
)
  [ -z "$uncovered" ] || while IFS= read -r u; do fail kit "kit/README.md 'What goes where' has no row for $u"; done <<< "$uncovered"
  # Every placeholder a kit file carries is one SKILL.md's Kit section says to replace: a new
  # project copied by that list must not keep one (elioo.security.roles={{role}}, a changeset id
  # elioo:{{date}}-create-schema).
  unnamed=$(python3 - "$d" "$S/SKILL.md" <<'PYEOF'
import os, re, sys
d, skill = sys.argv[1], sys.argv[2]
kit_section = open(skill).read().split("\n## Kit", 1)[1].split("\n## ", 1)[0]
named = set(re.findall(r"\{\{[A-Za-z][A-Za-z_-]*\}\}", kit_section))
used = {}
for root, dirs, files in os.walk(d):
    dirs[:] = [x for x in dirs if x not in ("build", ".gradle", "bin")]
    for f in files:
        rel = os.path.relpath(os.path.join(root, f), d)
        if rel == "README.md":
            continue
        for token in re.findall(r"\{\{[A-Za-z][A-Za-z_-]*\}\}", rel + "\n" + open(os.path.join(root, f), errors="replace").read()):
            used.setdefault(token, rel)
for token in sorted(set(used) - named):
    print(token + " (" + used[token] + ")")
PYEOF
)
  [ -z "$unnamed" ] || while IFS= read -r u; do fail kit "SKILL.md's Kit section does not name the placeholder $u"; done <<< "$unnamed"
  [ $FAILS -eq $before ] && ok kit
}

# --- skill -------------------------------------------------------------------
check_skill() {
  local before=$FAILS f=$S/SKILL.md lines phrase
  [ -f "$f" ] || { fail skill "$f missing"; return; }
  [ "$(head -n 1 "$f")" = "---" ] || fail skill "does not start with '---' frontmatter"
  grep -q '^name: elioo-java-style$' "$f" || fail skill "no 'name: elioo-java-style' line"
  grep -q '^description: ' "$f" || fail skill "no 'description:' line"
  lines=$(wc -l < "$f" | tr -d ' ')
  [ "$lines" -le 200 ] || fail skill "$lines lines (max 200)"
  for phrase in 'RULES.md' 'guide/' 'decisions.md' 'propose' 'CLAUDE.md' 'Stack guard' 'servlet' 'D20' \
                'elioo stack:' 'docs/evidence/' 'one stack per repository' '[servlet]' '00-how-to-use.md' \
                'platform/flags-server'; do
    grep -qF -- "$phrase" "$f" || fail skill "missing phrase '$phrase'"
  done
  # The guide's file range ends at its last section, so a new section moves the range end.
  phrase=$(basename "$(ls "$S"/guide/[0-9][0-9]-*.md | tail -n 1)")
  grep -qF -- "\`00-how-to-use.md\` to \`$phrase\`" "$f" \
    || fail skill "the guide's file range is not '\`00-how-to-use.md\` to \`$phrase\`', its last section"
  [ $FAILS -eq $before ] && ok skill
}

# --- platform ----------------------------------------------------------------
# The flags server (P47): a complete service under platform/flags-server, built from the servlet
# kit. Its core/ is a copy of the kit's, rendered with {{root}} = com.elioo.flags, so a fix in the
# kit is never lost in the server; only ErrorCode.java may differ (a server's own codes). Its
# catalog keeps the kit's Spring Boot and ff4j versions, and ff4j's REST module (JAX-RS, Jersey,
# Swagger 1) never reaches its build (spec §4).
PLATFORM_FLAGS_SERVER_FILES='settings.gradle
build.gradle
gradle/libs.versions.toml
gradle/integration-test-suite.gradle
gradle/spotless.gradle
gradle/wrapper/gradle-wrapper.properties
config/checkstyle/checkstyle.xml
docker/init-db.sql
src/main/java/com/elioo/flags/FlagsServerApplication.java
src/main/java/com/elioo/flags/config/FlagsServerProperties.java
src/main/java/com/elioo/flags/config/Ff4jConfig.java
src/main/java/com/elioo/flags/console/ConsoleServletConfig.java
src/main/resources/application.properties
src/main/resources/logback-spring.xml
src/main/resources/views/view-navbar.html
src/main/resources/views/view-home.html
src/main/resources/db/changelog/db.changelog-master.yaml
src/main/resources/db/changelog/create-schema.sql
src/main/resources/db/changelog/create-ff4j-features-table.sql
src/main/resources/db/changelog/create-ff4j-roles-table.sql
src/main/resources/db/changelog/create-ff4j-custom-properties-table.sql
src/main/resources/db/changelog/create-ff4j-properties-table.sql
src/main/resources/db/changelog/create-console-user-table.sql
src/main/resources/db/changelog/create-audit-event-table.sql
src/main/resources/db/changelog/create-flag-registration-table.sql
src/main/resources/db/changelog/grant-runtime-user.sql
src/integrationTest/java/com/elioo/flags/integration/AbstractFlagsServerTest.java
src/integrationTest/java/com/elioo/flags/integration/SchemaIntegrationTest.java
src/integrationTest/java/com/elioo/flags/integration/SecurityChainsIntegrationTest.java
src/integrationTest/java/com/elioo/flags/kit/core/flags/FlagDocument.java
src/integrationTest/java/com/elioo/flags/kit/core/flags/ReadContractIntegrationTest.java
src/main/java/com/elioo/flags/api/FlagReadController.java
src/main/java/com/elioo/flags/api/StaticTokenFilter.java
src/test/java/com/elioo/flags/api/StaticTokenFilterTest.java
src/integrationTest/java/com/elioo/flags/integration/ConsoleTabsIntegrationTest.java
src/test/java/com/elioo/flags/ClasspathTest.java
src/test/java/com/elioo/flags/config/FlagsServerPropertiesTest.java
src/main/java/com/elioo/flags/account/AccountService.java
src/main/java/com/elioo/flags/account/AccountStateFilter.java
src/main/java/com/elioo/flags/account/AdminUsersController.java
src/main/java/com/elioo/flags/account/BootstrapAdmin.java
src/main/java/com/elioo/flags/account/ConsolePrincipal.java
src/main/java/com/elioo/flags/account/ConsoleUser.java
src/main/java/com/elioo/flags/account/ConsoleUserDetailsService.java
src/main/java/com/elioo/flags/account/ConsoleUserMdcFilter.java
src/main/java/com/elioo/flags/account/ConsoleUsers.java
src/main/java/com/elioo/flags/account/LoginController.java
src/main/java/com/elioo/flags/account/PasswordController.java
src/main/java/com/elioo/flags/account/PasswordPolicy.java
src/main/java/com/elioo/flags/account/SignInEvents.java
src/main/java/com/elioo/flags/api/BodyLimitFilter.java
src/main/java/com/elioo/flags/api/FeatureJson.java
src/main/java/com/elioo/flags/api/PropertyJson.java
src/main/java/com/elioo/flags/api/Registrar.java
src/main/java/com/elioo/flags/api/RegistrationController.java
src/main/java/com/elioo/flags/api/RegistrationRequest.java
src/main/java/com/elioo/flags/api/RegistrationResult.java
src/main/java/com/elioo/flags/audit/Actor.java
src/main/java/com/elioo/flags/audit/ActorType.java
src/main/java/com/elioo/flags/audit/AuditController.java
src/main/java/com/elioo/flags/audit/AuditEvent.java
src/main/java/com/elioo/flags/audit/AuditQuery.java
src/main/java/com/elioo/flags/audit/AuditTrail.java
src/main/java/com/elioo/flags/audit/TargetType.java
src/main/java/com/elioo/flags/config/SecurityConfig.java
src/main/java/com/elioo/flags/console/OriginCheckFilter.java
src/main/java/com/elioo/flags/console/StaleController.java
src/main/java/com/elioo/flags/console/StaleFlags.java
src/main/java/com/elioo/flags/console/StaleReport.java
src/main/java/com/elioo/flags/store/AuditedFeatureStore.java
src/main/java/com/elioo/flags/store/AuditedPropertyStore.java
src/main/java/com/elioo/flags/store/FeatureState.java
src/main/java/com/elioo/flags/store/PropertyState.java
src/main/java/com/elioo/flags/store/RegisteredFlags.java
src/main/resources/application-local.properties
src/main/resources/db/changelog/add-console-user-credentials-version.sql
src/main/resources/db/changelog/constrain-console-user-username.sql
src/main/resources/db/changelog/revoke-runtime-flag-registration-delete.sql
src/main/resources/static/img/db/db-audited.png
src/main/resources/templates/audit.html
src/main/resources/templates/layout.html
src/main/resources/templates/login.html
src/main/resources/templates/password.html
src/main/resources/templates/stale.html
src/main/resources/templates/users.html
Dockerfile
.dockerignore
docker-compose.yml
README.md'

# The server's copied core: <kit layer>|<path under core/>. ErrorCode.java is copied too, but may
# gain the server's own codes, so it is only required, never compared.
PLATFORM_FLAGS_SERVER_CORE='common|config/ClockConfig.java
common|config/LoggingConfig.java
common|filters/HeaderNames.java
common|filters/MDCKeys.java
common|filters/RequestLogProperties.java
common|filters/TraceIds.java
common|response/ApiMeta.java
common|response/ApiResponse.java
common|response/PaginationMeta.java
common|response/ProblemDetail.java
common|util/Ids.java
common|util/PiiMasker.java
common|util/exception/AppException.java
common|util/exception/ErrorCodes.java
common|validation/ErrorCode.java
servlet|adapter/in/web/GlobalExceptionHandler.java
servlet|adapter/in/web/LastResortErrorHandler.java
servlet|filters/IWebFilter.java
servlet|security/SecurityErrorWriter.java'

# Prints a version from a catalog's [versions] table.
catalog_version() {
  awk -v key="$2" -F'=' '
    /^\[/ { inv = ($0 == "[versions]") ; next }
    inv { k = $1; gsub(/[ \t]/, "", k); if (k == key) { v = $2; gsub(/[ \t"]/, "", v); print v; exit } }
  ' "$1"
}

check_platform_flags_server() {
  local before=$FAILS p=$S/platform/flags-server rel layer core kit_file copy v_kit v_server lib hits
  [ -d "$p" ] || { fail platform "$p missing"; return; }
  [ -f scripts/build-flags-server.sh ] || fail platform "scripts/build-flags-server.sh missing"
  while IFS= read -r rel; do
    [ -f "$p/$rel" ] || fail platform "missing flags-server/$rel"
  done <<< "$PLATFORM_FLAGS_SERVER_FILES"
  [ -f tests/flags-server/up.sh ] || fail platform "tests/flags-server/up.sh missing"
  for phrase in FLAGS_READ_TOKENS 'never routed by the gateway' 'CREATE ROLE'; do
    grep -qF "$phrase" "$p/README.md" 2>/dev/null || fail platform "flags-server README lacks '$phrase'"
  done
  while IFS='|' read -r layer core; do
    kit_file="$S/kit/$layer/src/main/java/{{rootPath}}/core/$core"
    copy="$p/src/main/java/com/elioo/flags/core/$core"
    [ -f "$copy" ] || { fail platform "missing flags-server core/$core (a copy of kit/$layer)"; continue; }
    [ "$core" = validation/ErrorCode.java ] && continue
    if ! sed 's/{{root}}/com.elioo.flags/g' "$kit_file" | diff -q - "$copy" >/dev/null 2>&1; then
      fail platform "flags-server core/$core differs from kit/$layer/.../core/$core (rendered with {{root}} = com.elioo.flags)"
    fi
  done <<< "$PLATFORM_FLAGS_SERVER_CORE"
  # The contract test parses the server's answers with the clients' own parser: its copies of
  # FlagDocument and TenantFlagProperty (the override name it filters by) must be the kit's files,
  # rendered with {{root}} = com.elioo.flags.kit.
  for core in FlagDocument TenantFlagProperty; do
    copy="$p/src/integrationTest/java/com/elioo/flags/kit/core/flags/$core.java"
    kit_file="$S/kit/common/src/main/java/{{rootPath}}/core/flags/$core.java"
    if ! sed 's/{{root}}/com.elioo.flags.kit/g' "$kit_file" | diff -q - "$copy" >/dev/null 2>&1; then
      fail platform "flags-server $core copy $(copy_fault "$copy" "the kit's (rendered with {{root}} = com.elioo.flags.kit)")"
    fi
  done
  for lib in spring-boot ff4j; do
    v_kit=$(catalog_version "$S/kit/common/gradle/libs.versions.toml" "$lib")
    v_server=$(catalog_version "$p/gradle/libs.versions.toml" "$lib" 2>/dev/null)
    [ -n "$v_kit" ] && [ "$v_kit" = "$v_server" ] \
      || fail platform "flags-server catalog: $lib is '${v_server:-none}', the kit's is '${v_kit:-none}'"
  done
  hits=$(grep -niE 'ff4j-webapi|jersey|swagger' "$p/build.gradle" 2>/dev/null)
  [ -z "$hits" ] || while IFS= read -r h; do fail platform "flags-server build.gradle names ff4j's REST module: $h"; done <<< "$hits"
  [ $FAILS -eq $before ] && ok platform_flags_server
}

# --- hygiene -----------------------------------------------------------------
# Examples must not teach leaks or unsafe reads. Scans .java files only (READMEs
# may name the forbidden forms). getMessage() is banned outright, not only on
# one-line log calls, so a call split over lines cannot slip past. The only
# allowed form is errorCode.getMessage(): the catalogue's fixed default text.
check_hygiene() {
  local before=$FAILS dirs=() hits imports
  for t in "$S/templates" "$S/kit" "$S/platform"; do [ -d "$t" ] && dirs+=("$t"); done
  [ ${#dirs[@]} -eq 0 ] && { ok hygiene; return; }
  # ErrorCodes.java is the one reader: constraintName() parses the constraint's name out of a
  # driver message and never logs or returns the message (P17).
  hits=$(grep -rn --include='*.java' 'getMessage()' "${dirs[@]}" | grep -v '/core/util/exception/ErrorCodes\.java:' | sed -E 's/[Ee]rrorCode\.getMessage\(\)//g' | grep -F 'getMessage()')
  [ -z "$hits" ] || while IFS= read -r h; do fail hygiene "getMessage(): $h"; done <<< "$hits"
  hits=$(grep -rnE --include='*.java' 'getHeaders\(\)[,)]' "${dirs[@]}")
  [ -z "$hits" ] || while IFS= read -r h; do fail hygiene "header values passed whole: $h"; done <<< "$hits"
  hits=$(grep -rnF --include='*.java' '.findAll()' "${dirs[@]}")
  [ -z "$hits" ] || while IFS= read -r h; do fail hygiene "findAll(): $h"; done <<< "$hits"
  # The gateway's SessionReads is the one other reader: it re-reads a web session from Spring Session's
  # repository by id, after another request's refresh (P49, spec §5.4).
  hits=$(grep -rnF --include='*.java' '.findById(' "${dirs[@]}" | grep -v '/BaseRepositoryCustomImpl\.java:' \
    | grep -v '/platform/gateway/.*/auth/keycloak/SessionReads\.java:')
  [ -z "$hits" ] || while IFS= read -r h; do fail hygiene "findById(: $h"; done <<< "$hits"
  # Spotless import order: java, javax, jakarta, org, com, others; sorted inside a group; a blank
  # line only between groups. {{root}} is read as com.elioo. Static imports are skipped.
  imports=$(mktemp)
  while IFS= read -r j; do
    # The analytics templates render with feature=appointmentsperdoctorday (it sorts before core); the others read as vitalsign.
    feat=vitalsign; case $j in */templates/*/analytics/*) feat=appointmentsperdoctorday ;; esac
    awk -v file="$j" -v feat="$feat" '
      function grp(n,  t) { split(n, t, "."); if (t[1]=="java") return 1; if (t[1]=="javax") return 2;
        if (t[1]=="jakarta") return 3; if (t[1]=="org") return 4; if (t[1]=="com") return 5; return 6 }
      /^import static / { blank = 0; next }
      /^import / { n = $2; sub(/;$/, "", n); gsub(/\{\{root\}\}/, "com.elioo", n); gsub(/\{\{feature\}\}/, feat, n); gsub(/\{\{Feature\}\}/, "VitalSign", n); gsub(/\{\{owner\}\}/, "patient", n); gsub(/\{\{Owner\}\}/, "Patient", n); gsub(/\{\{Remote\}\}/, "DeviceHub", n); gsub(/\{\{Source\}\}/, "VitalSign", n); gsub(/\{\{source\}\}/, "vitalsign", n); gsub(/\{\{sourceCamel\}\}/, "vitalSign", n); gsub(/\{\{Ref\}\}/, "DeviceModel", n); g = grp(n)
        if (prev != "") {
          if (g < pg) printf "FAIL hygiene: import group order: %s:%d %s\n", file, NR, n
          else if (g == pg && n < prev) printf "FAIL hygiene: import not sorted: %s:%d %s\n", file, NR, n
          else if (g == pg && blank) printf "FAIL hygiene: blank line inside an import group: %s:%d %s\n", file, NR, n
          else if (g > pg && !blank) printf "FAIL hygiene: no blank line between import groups: %s:%d %s\n", file, NR, n
        }
        prev = n; pg = g; blank = 0; next }
      /^$/ { blank = 1; next }
      /^(public |final |abstract |class |interface |enum |@)/ { exit }
    ' "$j"
  done < <(find "${dirs[@]}" -name '*.java') > "$imports"
  while IFS= read -r line; do fail hygiene "${line#FAIL hygiene: }"; done < "$imports"
  rm -f "$imports"
  check_compose_ports
  [ $FAILS -eq $before ] && ok hygiene
}

# Every port a compose file publishes binds 127.0.0.1, never every interface: the files hold local passwords and the
# kit's mock issuer mints a token with any role for any caller (GUIDE §12, R3-N-35). Read: every tracked file named
# *compose*.yml/.yaml, and the ```yaml blocks of every tracked Markdown file (the guide's compose sample). A short
# mapping must start "127.0.0.1:"; a long-syntax or flow-style ports list is refused too.
check_compose_ports() {
  local files=() f hits
  while IFS= read -r f; do [ -f "$f" ] && files+=("$f"); done < <(git ls-files -- ':!tests/behaviour/**' 2>/dev/null \
    | grep -E '(^|/)[^/]*compose[^/]*\.ya?ml$|\.md$')
  [ ${#files[@]} -gt 0 ] || { fail hygiene "no compose file or Markdown found for the port check (not a git checkout?)"; return; }
  hits=$(awk '
    FNR == 1 { md = (FILENAME ~ /\.md$/); fence = 0; inports = 0 }
    md && /^```/ { fence = !fence && /^```ya?ml/; inports = 0; next }
    md && !fence { next }
    /^[[:space:]]*#/ || /^[[:space:]]*$/ { next }
    {
      match($0, /^ */); ind = RLENGTH
      if (inports) {
        if (ind > pind && $0 ~ /^ *- /) {
          e = $0; sub(/^ *- */, "", e); sub(/[[:space:]]+#.*$/, "", e); gsub(/["\047]/, "", e)
          if (e !~ /^127\.0\.0\.1:/) print FILENAME ":" FNR ": " e
          next
        }
        if (ind > pind) next
        inports = 0
      }
      if ($0 ~ /^ *ports:[[:space:]]*$/) { inports = 1; pind = ind }
      else if ($0 ~ /^ *ports:[[:space:]]*\[/) print FILENAME ":" FNR ": flow-style ports list"
    }
  ' "${files[@]}")
  [ -z "$hits" ] || while IFS= read -r f; do fail hygiene "compose port not bound to 127.0.0.1: $f"; done <<< "$hits"
}

# --- platform ----------------------------------------------------------------
# platform/kafka/: Strimzi manifests, compose, replay script. Plain text checks (no yq, no kubectl).
check_platform_kafka() {
  local k=$S/platform/kafka f rel t name tn img tags tag n
  for rel in strimzi/kafka.yaml strimzi/metrics/kafka-metrics.yaml \
             strimzi/topics/appointment.appointment.v1.yaml strimzi/topics/reporting.dlt.appointment.appointment.v1.yaml \
             strimzi/topics/appointment.reminder-due.v1.yaml strimzi/topics/appointment.audit.v1.yaml \
             strimzi/topics/gateway.activity.v1.yaml strimzi/users/appointment.yaml strimzi/users/reporting.yaml \
             strimzi/users/audit.yaml strimzi/users/gateway.yaml strimzi/users/analytics.yaml strimzi/topics/analytics.dlt.platform.tenant.v1.yaml strimzi/users/kafka-ui.yaml strimzi/kafka-ui.yaml strimzi/kafka-ui-networkpolicy.yaml strimzi/kustomization.yaml strimzi/one-node/kustomization.yaml \
             strimzi/connect/kafka-connect.yaml strimzi/connect/rbac.yaml strimzi/connect/connect-metrics.yaml strimzi/users/kafka-connect.yaml \
             strimzi/topics/connect.configs.yaml strimzi/topics/connect.offsets.yaml strimzi/topics/connect.status.yaml \
             connect/Dockerfile connect/connect-distributed.properties connect/register-connectors.sh \
             compose.yml compose/render-topics.sh compose/create-topics.sh dlt-replay.sh check-manifests.sh README.md GO-LIVE.md; do
    [ -f "$k/$rel" ] || fail platform "missing platform/kafka/$rel"
  done
  [ -d "$k" ] || return
  for f in "$k"/strimzi/topics/*.yaml; do
    [ -f "$f" ] || continue
    name=$(awk '/^  name:/ {print $2; exit}' "$f"); tn=$(awk '/^  topicName:/ {print $2; exit}' "$f")
    # A resource name holds no underscore (cdc.<context>.cdc_heartbeat is cdc.<context>.cdc-heartbeat), so it is compared with its dashes.
    [ -n "$tn" ] && [ "${tn//_/-}" = "$name" ] || fail platform "$f: spec.topicName ($tn) must equal metadata.name ($name)"
    case $name in
      connect.*)
        # Connect's own storage topics (P52): compacted, 1/25/5 partitions by name.
        case $name in connect.configs) n=1 ;; connect.offsets) n=25 ;; connect.status) n=5 ;; *) n=0 ;; esac
        [ "$n" -gt 0 ] || fail platform "$f: unknown Connect topic $name"
        for t in 'cleanup.policy: compact' "partitions: $n\$" '  replicas: 3' 'min.insync.replicas: 2'; do
          grep -q "$t" "$f" || fail platform "$f: Connect topic lacks '$t'"
        done ;;
      cdc.signal.*)
        for t in 'cleanup.policy: delete' 'partitions: 1$' 'retention.ms: 604800000'; do
          grep -q "$t" "$f" || fail platform "$f: signal topic lacks '$t'"
        done ;;
      cdc.heartbeat.*)
        for t in 'cleanup.policy: delete' 'partitions: 1$' 'retention.ms: 86400000'; do
          grep -q "$t" "$f" || fail platform "$f: heartbeat topic lacks '$t'"
        done ;;
      cdc.*.*)
        for t in 'cleanup.policy: delete' 'partitions: 6$' 'retention.ms: 604800000' '  replicas: 3' 'min.insync.replicas: 2'; do
          grep -q "$t" "$f" || fail platform "$f: CDC topic lacks '$t'"
        done ;;
      *.dlt.*)
        grep -q 'cleanup.policy: delete' "$f" && grep -q 'retention.ms: 1209600000' "$f" && grep -q 'partitions: 6' "$f" \
          || fail platform "$f: dead-letter topic needs delete, retention.ms 1209600000, 6 partitions" ;;
      *.audit.v1)
        # An audit topic (GUIDE §17): delete, 7 days, 3 partitions (keyed entityType:entityId; one chain stream per partition).
        for t in 'cleanup.policy: delete' 'retention.ms: 604800000' 'partitions: 3' '  replicas: 3' 'min.insync.replicas: 2'; do
          grep -q "$t" "$f" || fail platform "$f: audit topic lacks '$t'"
        done ;;
      gateway.activity.v1)
        # The gateway's activity topic (GUIDE §17): delete, 3 days, 6 partitions.
        for t in 'cleanup.policy: delete' 'retention.ms: 259200000' 'partitions: 6' '  replicas: 3' 'min.insync.replicas: 2'; do
          grep -q "$t" "$f" || fail platform "$f: activity topic lacks '$t'"
        done ;;
      *)
        if grep -q 'cleanup.policy: delete' "$f"; then
          grep -q 'retention.ms: 604800000' "$f" && grep -q 'partitions: 6' "$f" || fail platform "$f: domain-event topic needs delete, retention.ms 604800000, 6 partitions"
          continue
        fi
        # min.compaction.lag.ms = delete.retention.ms: a consumer away up to 7 days still reads DELETED, not only the tombstone.
        for t in 'cleanup.policy: compact' 'partitions: 6' '  replicas: 3' 'min.insync.replicas: 2' 'delete.retention.ms: 604800000' \
                 'min.compaction.lag.ms: 604800000'; do
          grep -q "$t" "$f" || fail platform "$f: data topic lacks '$t'"
        done ;;
    esac
  done
  # The analytics service with tenancy (P52): its login (Read platform.tenant.v1, group analytics-tenant-removal, Write
  # analytics.dlt.), its dead-letter topic, both in each kustomization.
  if [ -f "$k/strimzi/users/analytics.yaml" ]; then
    for t in 'name: platform.tenant.v1' 'name: analytics-tenant-removal' 'name: analytics.dlt.' 'patternType: prefix'; do
      grep -qF -- "$t" "$k/strimzi/users/analytics.yaml" || fail platform "strimzi/users/analytics.yaml lacks '$t'"
    done
  fi
  for f in strimzi/kustomization.yaml strimzi/one-node/kustomization.yaml; do
    for t in topics/analytics.dlt.platform.tenant.v1.yaml users/analytics.yaml; do
      grep -qF -- "$t" "$k/$f" || fail platform "$f does not list $t"
    done
  done
  if [ -f "$k/strimzi/kafka.yaml" ]; then
    for t in 'auto.create.topics.enable: false' 'default.replication.factor: 3' 'min.insync.replicas: 2'; do
      grep -q "$t" "$k/strimzi/kafka.yaml" || fail platform "kafka.yaml lacks '$t'"
    done
  fi
  # Images carry a tag and never :latest.
  while IFS= read -r img; do
    case $img in *:latest|*:) fail platform "image on :latest: $img" ;; esac
    case ${img##*/} in *:*) ;; *) fail platform "image without a tag: $img" ;; esac
  done < <(grep -rhE '^\s*-?\s*image:' "$k" --include='*.yml' --include='*.yaml' | sed -E 's/^[^:]*image:[[:space:]]*//; s/["'\'']//g')
  # One apache/kafka tag across platform compose, the kits' integration tests, both demos' compose files
  # and the demos' copies of the integration test (M15).
  tags=$(grep -rhoE 'apache/kafka:[A-Za-z0-9._-]+' "$k/compose.yml" "$S"/kit/*/messaging/src/integrationTest \
    demo/docker-compose.yml demo-servlet/docker-compose.yml demo/services demo-servlet/services \
    --include='*.yml' --include='AbstractMessagingIntegrationTest.java' 2>/dev/null | sort -u)
  n=$(printf '%s\n' "$tags" | grep -c .)
  for t in reactive servlet; do
    [ -f "$S/kit/$t/messaging/src/integrationTest/java/{{rootPath}}/integration/messaging/AbstractMessagingIntegrationTest.java" ] \
      || fail platform "kit/$t AbstractMessagingIntegrationTest.java not found for the apache/kafka tag check"
  done
  for d in demo demo-servlet; do
    grep -q 'image: apache/kafka:' "$d/docker-compose.yml" 2>/dev/null \
      || fail platform "$d/docker-compose.yml has no apache/kafka image for the tag check"
    for t in appointment reporting; do
      [ -f "$d/services/$t/src/integrationTest/java/com/elioo/$t/integration/messaging/AbstractMessagingIntegrationTest.java" ] \
        || fail platform "$d/services/$t AbstractMessagingIntegrationTest.java not found for the apache/kafka tag check"
    done
    # The demos' kafka/ holds copies of the platform's scripts and their topics; a copy never drifts.
    for rel in dlt-replay.sh compose/render-topics.sh compose/create-topics.sh \
               topics/appointment.appointment.v1.yaml topics/reporting.dlt.appointment.appointment.v1.yaml \
               topics/analytics.dlt.platform.tenant.v1.yaml \
               topics/appointment.audit.v1.yaml topics/gateway.activity.v1.yaml \
               topics/platform.tenant.v1.yaml topics/platform.tenant-migration.v1.yaml \
               topics/platform.tenant-command.v1.yaml topics/platform.tenant-command-result.v1.yaml \
               topics/cdc.appointment.appointment.yaml topics/cdc.appointment.doctor.yaml topics/cdc.appointment.cdc-heartbeat.yaml \
               topics/cdc.signal.appointment.yaml topics/cdc.heartbeat.appointment.yaml \
               topics/connect.configs.yaml topics/connect.offsets.yaml topics/connect.status.yaml; do
      case $rel in topics/*) f=$k/strimzi/$rel ;; *) f=$k/$rel ;; esac
      cmp -s "$f" "$d/kafka/$rel" || fail platform "$d/kafka/$rel is not a copy of ${f#"$S"/}"
    done
  done
  [ "$n" -eq 1 ] || fail platform "apache/kafka tag differs or is missing (found: $(echo $tags))"
  # The Connect image's base is the Strimzi build of the same Kafka version (P52).
  if [ -f "$k/connect/Dockerfile" ]; then
    kv=${tags#apache/kafka:}
    grep -qE "^FROM quay\.io/strimzi/kafka:[0-9.]+-kafka-$kv\$" "$k/connect/Dockerfile" \
      || fail platform "connect/Dockerfile FROM must name strimzi/kafka:<strimzi>-kafka-$kv (the apache/kafka tag)"
  fi
  for f in "$k"/*.sh "$k"/compose/*.sh "$k"/connect/*.sh; do
    [ -f "$f" ] && { bash -n "$f" 2>/dev/null || fail platform "bash -n failed: $f"; }
  done
  # dlt_replay_refuses_compacted_without_key
  if [ -f "$k/dlt-replay.sh" ]; then
    awk '/compact/ {seen=1} seen && /exit 2/ {found=1} END {exit !found}' "$k/dlt-replay.sh" \
      || fail platform "dlt_replay_refuses_compacted_without_key: dlt-replay.sh has no exit 2 after a compact test"
  fi
  # The Kafka UI reads every topic (R3-N-45): it asks for a login whose account comes from a Secret, and a NetworkPolicy
  # that admits no pod selects it, listed in both kustomizations.
  if [ -f "$k/strimzi/kafka-ui.yaml" ]; then
    grep -qE '^  AUTH_TYPE: (LOGIN_FORM|OAUTH2|LDAP)$' "$k/strimzi/kafka-ui.yaml" \
      || fail platform "strimzi/kafka-ui.yaml: no AUTH_TYPE (kafbat's default is DISABLED: every request is let in)"
    for t in SPRING_SECURITY_USER_NAME SPRING_SECURITY_USER_PASSWORD; do
      awk -v n="$t" '$0 ~ "- name: " n "$" {f=NR} f && NR==f+1 {v = /valueFrom:/} f && NR==f+2 {ok = v && /secretKeyRef:/} END {exit !ok}' "$k/strimzi/kafka-ui.yaml" \
        || fail platform "strimzi/kafka-ui.yaml: $t must come from a Secret (valueFrom.secretKeyRef)"
    done
  fi
  # Secrets by reference only (AG-N-74 a), over every Strimzi manifest (Kafka UI, Connect, the users).
  [ -d "$k/strimzi" ] && check_k8s_secret_refs platform "$k/strimzi"
  if [ -f "$k/strimzi/kafka-ui-networkpolicy.yaml" ]; then
    f=$k/strimzi/kafka-ui-networkpolicy.yaml
    grep -q '^kind: NetworkPolicy$' "$f" && grep -qE '^      app: kafka-ui$' "$f" && grep -qE '^  policyTypes: \[Ingress\]$' "$f" \
      && grep -qE '^  ingress: \[\]$' "$f" \
      || fail platform "strimzi/kafka-ui-networkpolicy.yaml: must be a NetworkPolicy selecting app: kafka-ui with policyTypes [Ingress] and ingress: []"
    grep -qxF '  - kafka-ui-networkpolicy.yaml' "$k/strimzi/kustomization.yaml" \
      || fail platform "strimzi/kustomization.yaml does not list kafka-ui-networkpolicy.yaml"
    grep -qxF '  - ../kafka-ui-networkpolicy.yaml' "$k/strimzi/one-node/kustomization.yaml" \
      || fail platform "strimzi/one-node/kustomization.yaml does not list kafka-ui-networkpolicy.yaml"
  fi
  # kubeconform looks a schema up as {{.ResourceKind}} in lower case; the converted Strimzi CRDs must be named so (R3-N-46).
  if [ -f "$k/check-manifests.sh" ]; then
    grep -qF "f\"{kind.lower()}_{v['name']}.json\"" "$k/check-manifests.sh" \
      || fail platform "check-manifests.sh: the converted CRD schema file name must use kind.lower() (kubeconform's ResourceKind)"
  fi
}

# A script that runs python3 -I probes PyYAML with python3 -I too: -I ignores PYTHONPATH and the user site, so a probe
# without it can pass where the run then fails (R3-N-48).
check_platform_python_probe() {
  local f
  while IFS= read -r f; do
    grep -qF 'python3 -I' "$f" || continue
    grep -qE "python3 -c ['\"]import yaml" "$f" && fail platform "$f: probes PyYAML without -I but runs python3 -I"
  done < <(git ls-files -- '*.sh' ':!tests/behaviour/**' 2>/dev/null)
}

# platform/keycloak/ and platform/firebase/: the Keycloak overlay scripts and the Firebase role tool. Later tasks append
# their paths (relative to $S/platform) to PLATFORM_FILES. Their shell scripts (and scripts/build-keycloak-overlay.sh) must be executable,
# start with the env-bash shebang, set -u -o pipefail, pass bash -n and (when installed) the
# linter run as "shellcheck -x". A file named *-lib.sh is a sourced library: it starts with
# "# shellcheck shell=bash" and is exempt from the executable, shebang and set checks.
# No private key material, and no secret-named key in an env file.
PLATFORM_FILES=(keycloak/compose.yml keycloak/realms/demo-realm.json keycloak/demo.env
  keycloak/overlay-lib.sh keycloak/apply-overlay.sh keycloak/conformance.sh
  keycloak/overlay.env.example keycloak/README.md keycloak/GO-LIVE.md
  firebase/README.md firebase/roles-tool/build.gradle firebase/roles-tool/gradlew
  firebase/roles-tool/src/main/java/com/elioo/platform/firebase/roles/RolesCommand.java
  firebase/roles-tool/src/main/java/com/elioo/platform/firebase/roles/RolesTool.java)

check_platform_auth() {
  local d=$S/platform f rel hits lint=0 scripts=()
  if [ ${#PLATFORM_FILES[@]} -gt 0 ]; then
    for rel in "${PLATFORM_FILES[@]}"; do
      [ -f "$d/$rel" ] || fail platform "$rel missing"
    done
  fi
  # The kafka/ scripts keep their own checks (bash -n; two are POSIX sh run inside a container).
  [ -d "$d" ] && while IFS= read -r f; do scripts+=("$f"); done < <(find "$d/keycloak" "$d/firebase" -name '*.sh' -not -path '*/build/*' -not -path '*/.gradle/*' -not -path '*/bin/*' | sort)
  [ -f scripts/build-keycloak-overlay.sh ] && scripts+=(scripts/build-keycloak-overlay.sh)
  command -v shellcheck >/dev/null 2>&1 && lint=1
  if [ ${#scripts[@]} -gt 0 ]; then
    for f in "${scripts[@]}"; do
      case $f in
        *-lib.sh)
          [ "$(head -n 1 "$f")" = "# shellcheck shell=bash" ] || fail platform "$f: first line is not '# shellcheck shell=bash'" ;;
        *)
          [ -x "$f" ] || fail platform "$f: not executable"
          [ "$(head -n 1 "$f")" = "#!/usr/bin/env bash" ] || fail platform "$f: first line is not '#!/usr/bin/env bash'"
          grep -qF 'set -u -o pipefail' "$f" || fail platform "$f: no 'set -u -o pipefail'" ;;
      esac
      bash -n "$f" 2>/dev/null || fail platform "$f: bash -n fails"
      if [ $lint -eq 1 ]; then shellcheck -x "$f" >/dev/null 2>&1 || fail platform "$f: shellcheck -x fails"; fi
    done
  fi
  [ $lint -eq 1 ] || skip platform "shellcheck not on PATH; the platform scripts are not linted"
  local g=$S/guide/06-inbound.md t
  grep -qxF '### Auth providers: Keycloak or Firebase' "$g" || fail platform "guide/06-inbound.md: no '### Auth providers: Keycloak or Firebase'"
  for t in 'C13' 'platform/keycloak/README.md' 'platform/firebase/README.md' 'if a system cannot accept these, it uses Keycloak'; do
    grep -qF -- "$t" "$g" || fail platform "guide/06-inbound.md: missing '$t'"
  done
  grep -qF 'platform/keycloak/' "$S/SKILL.md" || fail platform "SKILL.md: no mention of platform/keycloak/"
  awk '/^## P48 /{f=1;next} /^## /{f=0} f&&/^Status: accepted$/{ok=1} END{exit !ok}' "$S/decisions.md" || fail platform "decisions.md: no '## P48 ' with 'Status: accepted'"
  if [ -d "$d" ]; then
    hits=$(grep -rnE -e 'BEGIN PRIVATE KEY' -e 'BEGIN RSA PRIVATE KEY' -e '"private_key"' --exclude-dir=build --exclude-dir=.gradle --exclude-dir=bin "$d" 2>/dev/null)
    [ -z "$hits" ] || while IFS= read -r f; do fail platform "private key material: ${f%%:*}"; done <<< "$hits"
    hits=$(find "$d" \( -name '*.env' -o -name '*.env.example' \) -not -path '*/build/*' -not -path '*/.gradle/*' -not -path '*/bin/*' -exec grep -HnE '^[[:space:]]*[A-Za-z0-9_]*(PASSWORD|SECRET|KC_ADMIN_USER)[A-Za-z0-9_]*[[:space:]]*=' {} + 2>/dev/null)
    [ -z "$hits" ] || while IFS= read -r f; do fail platform "secret key in env file: ${f%%:*}"; done <<< "$hits"
  fi
}

# check_k8s_secret_refs <part> <dir or file>...: secrets by reference only (AG-N-74 a). scripts/k8s-secret-refs.py reads
# the manifests with PyYAML (quoted names and flow style included): a secret-like env variable comes from
# valueFrom.secretKeyRef only (not a value, configMapKeyRef or fieldRef); a ConfigMap, and the YAML, properties and env
# files it holds, gives a secret-like key no literal; an envFrom ConfigMap is one of the same directory; a connector's
# credentials are ${secrets:...}/${file:...} references; a CloudNativePG login has a passwordSecret. Without PyYAML it
# is skipped, like the other PyYAML checks.
check_k8s_secret_refs() {
  local part=$1 out line
  shift
  command -v python3 >/dev/null 2>&1 || { fail "$part" "python3 not found: k8s secret references are not checked"; return; }
  python3 -I -c 'import yaml' >/dev/null 2>&1 \
    || { skip "$part" "the k8s secret-reference check needs python3 with PyYAML ($*)"; return; }
  out=$(python3 -I scripts/k8s-secret-refs.py "$@" 2>&1) && return
  while IFS= read -r line; do [ -n "$line" ] && fail "$part" "k8s secret reference: $line"; done <<< "$out"
}

# The audit service (P46) is built from the servlet kit (AG-N-73). These core/ files are copies of the kit's, rendered with
# {{root}} = com.elioo.audit, byte for byte: <source set>|<kit layer>|<path under core/>, the kit file at
# kit/<layer>/src/<set>/java/{{rootPath}}/core/<path> and the copy at platform/audit/src/<set>/java/com/elioo/audit/core/<path>.
# The layer may be a kit module (common/messaging). Not listed, on purpose (platform/audit/README.md): its own files
# (the quarantine design's messaging classes, InboundTenantBaggageTest, GlobalExceptionHandlerTest, whose kit version
# wants a retry-after code the audit lacks) and the kept drifts (validation/ErrorCode without tenancy codes;
# messaging/CloudEventHeaders, MessagingErrorConfig and TransientFailures with its test: quarantine in place of a
# dead-letter topic). The kit's core/cache is not copied: the audit makes no downstream lookups.
PLATFORM_AUDIT_CORE='main|common/messaging|messaging/MessagingProperties.java
main|common|config/ClockConfig.java
main|common|config/HttpClientPool.java
main|common|config/HttpClientProperties.java
main|common|config/LoggingConfig.java
main|common|filters/HeaderNames.java
main|common|filters/MDCKeys.java
main|common|filters/RequestLogProperties.java
main|common|filters/TraceIds.java
main|common|filters/UserIdBaggage.java
main|common|response/ApiMeta.java
main|common|response/ApiResponse.java
main|common|response/PaginationMeta.java
main|common|response/ProblemDetail.java
main|common|util/Ids.java
main|common|util/PiiMasker.java
main|common|util/exception/AppException.java
main|common|util/exception/ErrorCodes.java
main|common|validation/PageSizeRule.java
main|servlet|adapter/in/web/GlobalExceptionHandler.java
main|servlet|adapter/in/web/PageSizeInterceptor.java
main|servlet|config/BaggageConfig.java
main|servlet|config/HttpClientConfig.java
main|servlet|config/PageSizeConfig.java
main|servlet|config/PoolSettingsCheck.java
main|servlet|filters/IWebFilter.java
test|common/messaging|messaging/MessagingPropertiesTest.java
test|common|filters/TraceIdsTest.java
test|common|filters/UserIdBaggageTest.java
test|common|response/ApiResponseTest.java
test|common|response/ProblemDetailTest.java
test|common|util/IdsTest.java
test|common|util/PiiMaskerTest.java
test|common|util/exception/ErrorCodesTest.java
test|common|validation/PageSizeRuleTest.java
test|servlet|config/HttpClientConfigTest.java
test|servlet|config/PoolSettingsCheckTest.java
test|servlet|filters/IWebFilterTest.java'

check_platform_audit_core() {
  local before=$FAILS a=$S/platform/audit set layer core kit_file copy
  [ -d "$a" ] || { fail platform "$a missing"; return; }
  while IFS='|' read -r set layer core; do
    kit_file="$S/kit/$layer/src/$set/java/{{rootPath}}/core/$core"
    copy="$a/src/$set/java/com/elioo/audit/core/$core"
    [ -f "$kit_file" ] || { fail platform "PLATFORM_AUDIT_CORE names kit/$layer/src/$set/.../core/$core, which the kit no longer has"; continue; }
    if ! sed 's/{{root}}/com.elioo.audit/g' "$kit_file" | cmp -s - "$copy"; then
      fail platform "audit core/$core (src/$set) $(copy_fault "$copy" "kit/$layer/src/$set/java/{{rootPath}}/core/$core rendered with {{root}} = com.elioo.audit") (fix: copy the kit file, rendered)"
    fi
  done <<< "$PLATFORM_AUDIT_CORE"
  [ $FAILS -eq $before ] && ok platform_audit_core
}

# platform/audit/: the audit service's docs and Kubernetes manifests (GUIDE §17); its secret references through
# check_k8s_secret_refs (PyYAML). Its kit copies are check_platform_audit_core's.
check_platform_audit() {
  local a=$S/platform/audit rel f
  for rel in README.md GO-LIVE.md k8s/deployment.yaml k8s/service.yaml k8s/ingress-internal.yaml k8s/networkpolicy.yaml \
             k8s/migrate-job.yaml k8s/retention-cronjob.yaml k8s/retention-configmap.yaml; do
    [ -f "$a/$rel" ] || fail platform "missing platform/audit/$rel"
  done
  if [ -f "$a/k8s/deployment.yaml" ]; then
    grep -qE '^  replicas: 1$' "$a/k8s/deployment.yaml" || fail platform "audit deployment.yaml: needs 'replicas: 1' (one writer per chain)"
    grep -qE '^    type: Recreate$' "$a/k8s/deployment.yaml" || fail platform "audit deployment.yaml: needs 'type: Recreate'"
    grep -q 'AUDIT_DB_MIGRATION' "$a/k8s/deployment.yaml" && fail platform "audit deployment.yaml: the service never holds the owner's credentials"
  fi
  # A22: the service signs and checks digests, so it needs a digest destination and key; the owner's runs (migrate,
  # retention) use neither and never hold the key beside the owner's password (R3-N-36).
  if [ -f "$a/k8s/deployment.yaml" ]; then
    grep -q 'AUDIT_DIGEST_DESTINATION' "$a/k8s/deployment.yaml" && grep -q 'AUDIT_DIGEST_KEY' "$a/k8s/deployment.yaml" \
      || fail platform "audit deployment.yaml: needs AUDIT_DIGEST_DESTINATION and AUDIT_DIGEST_KEY"
  fi
  for f in migrate-job.yaml retention-cronjob.yaml; do
    [ -f "$a/k8s/$f" ] || continue
    grep -q 'AUDIT_DIGEST_KEY' "$a/k8s/$f" && fail platform "audit $f: an owner's run holds no digest key"
  done
  # The retentions: the service (verify, the digests' object lock) and the retention run drop and trust by the same
  # values, so both read each from the one ConfigMap key, never a value of their own (AG-N-55).
  for f in deployment.yaml retention-cronjob.yaml; do
    [ -f "$a/k8s/$f" ] || continue
    for v in AUDIT_RETENTION:audit-retention ACTIVITY_RETENTION:activity-retention; do
      awk -v name="${v%%:*}" -v key="${v#*:}" '$0 ~ "- name: " name "$" {n=NR; next}
        n && NR<=n+2 && $0 ~ "configMapKeyRef: \\{name: audit-retention, key: " key "\\}" {ok=1} END {exit !ok}' "$a/k8s/$f" \
        || fail platform "audit $f: ${v%%:*} must come from configMapKeyRef audit-retention, key ${v#*:}"
    done
  done
  # The audit event's contract: the ingest's fixture is a byte copy of the kit's example, so producer and consumer never
  # drift (R3-N-39).
  cmp -s "$S/kit/common/messaging/src/test/resources/audit/audit-event-v1.json" \
    "$a/src/test/resources/contract/audit-event-v1.json" \
    || fail platform "platform/audit contract/audit-event-v1.json is not a copy of kit/common/messaging/src/test/resources/audit/audit-event-v1.json"
  # Secrets by reference only (AG-N-74 a): scripts/k8s-secret-refs.py.
  check_k8s_secret_refs platform "$a/k8s"
}

# Prints a file with every {{key}} of the gateway's kit-values.env filled in.
gateway_render() {
  perl -pe 'BEGIN { open(my $f, "<", $ENV{GW_VALUES}) or die; while (<$f>) { chomp; next if /^\s*(#|$)/; my ($k, $v) = split /=/, $_, 2; $m{$k} = $v; } }
    s/\{\{([A-Za-z_-]+)\}\}/exists $m{$1} ? $m{$1} : "{{$1}}"/ge' "$@"
}

# Prints a catalog's entries as comparable lines: comments and blank lines gone, spaces squeezed.
catalog_lines() {
  sed -E 's/#.*$//; s/[[:space:]]+/ /g; s/^ //; s/ $//' "$1" | grep -v '^$'
}

# platform/gateway/ (P49): the kit files it copies must equal the kit's, rendered with its
# kit-values.env (kit-files.txt lists them and says where each copy lives). ErrorCode.java is the
# kit file plus error-codes.txt at the kit's anchor; the catalog is a superset of the kit's.
# scripts/build-gateway.sh runs this part first and prints its first failure.
check_platform_gateway() {
  local before=$FAILS g=$S/platform/gateway rel in dest shown kit_ec anchor='// Domain codes go here, one block per slice' line
  [ -d "$g" ] || { fail platform "$g missing"; return; }
  [ -f scripts/build-gateway.sh ] || fail platform "scripts/build-gateway.sh missing"
  for rel in kit-values.env kit-files.txt error-codes.txt settings.gradle gradle/libs.versions.toml gradle/integration-test-suite.gradle; do
    [ -f "$g/$rel" ] || fail platform "missing gateway/$rel"
  done
  [ -f "$g/kit-values.env" ] && [ -f "$g/kit-files.txt" ] || return
  export GW_VALUES=$g/kit-values.env
  while IFS= read -r rel; do
    case $rel in ''|\#*) continue ;; esac
    in=${rel#*/}
    case $in in
      Dockerfile)                         dest=Dockerfile ;;
      gradle/build.gradle)                dest=build.gradle ;;
      gradle/spotless.gradle)             dest=gradle/spotless.gradle ;;
      config/checkstyle/checkstyle.xml)   dest=config/checkstyle/checkstyle.xml ;;
      src/main/java/*)                    dest=services/gateway/src/main/java/${in#src/main/java/} ;;
      src/main/resources/*)               dest=services/gateway/src/main/resources/${in#src/main/resources/} ;;
      *src/test/resources/*)              dest=services/gateway/src/test/resources/${in#*src/test/resources/} ;;
      *) fail platform "kit-files.txt: no destination for $rel"; continue ;;
    esac
    dest=$(printf '%s' "$dest" | gateway_render)
    shown=${dest#services/gateway/src/main/java/com/elioo/gateway/}
    if [ ! -f "$g/$dest" ]; then
      fail platform "kit drift in $shown (missing)"
    elif ! gateway_render "$S/kit/$rel" | diff -q - "$g/$dest" >/dev/null 2>&1; then
      fail platform "kit drift in $shown"
    fi
  done < "$g/kit-files.txt"
  # ErrorCode.java: the kit file with error-codes.txt inserted after the anchor line.
  dest=$g/services/gateway/src/main/java/com/elioo/gateway/core/validation/ErrorCode.java
  kit_ec=$S/kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java
  if [ ! -f "$dest" ]; then
    fail platform "kit drift in core/validation/ErrorCode.java (missing)"
  else
    grep -qF "$anchor" "$kit_ec" || fail platform "the kit's ErrorCode.java has no anchor line '$anchor'"
    if ! gateway_render "$kit_ec" | CODES=$g/error-codes.txt ANCHOR=$anchor perl -0pe \
         'BEGIN { local $/; open(my $f, "<", $ENV{CODES}) or die; $c = <$f>; } s/(\Q$ENV{ANCHOR}\E\n)/$1$c/' \
         | diff -q - "$dest" >/dev/null 2>&1; then
      fail platform "kit drift in core/validation/ErrorCode.java"
    fi
  fi
  # The catalog: every line of the kit's, unchanged, and the gateway's own on top.
  if [ -f "$g/gradle/libs.versions.toml" ]; then
    while IFS= read -r line; do
      catalog_lines "$g/gradle/libs.versions.toml" | grep -qxF -- "$line" \
        || fail platform "gateway catalog lacks the kit's line: $line"
    done < <(catalog_lines "$S/kit/common/gradle/libs.versions.toml")
  fi
  # The activity record's contract: a byte copy of the audit service's, so producer and consumer never drift.
  cmp -s "$S/platform/audit/src/test/resources/contract/activity-record-v1.json" \
    "$g/services/gateway/src/test/resources/activity/activity-record-v1.json" \
    || fail platform "gateway activity-record-v1.json is not a copy of platform/audit/src/test/resources/contract/activity-record-v1.json"
  cmp -s "$S/platform/audit/src/test/resources/contract/activity-record-v1-tenant.json" \
    "$g/services/gateway/src/test/resources/activity/activity-record-v1-tenant.json" \
    || fail platform "gateway activity-record-v1-tenant.json is not a copy of platform/audit/src/test/resources/contract/activity-record-v1-tenant.json"
  # The image, the manifests and the README (the rest of the gateway's delivery).
  for rel in README.md Dockerfile k8s/deployment.yaml k8s/service.yaml k8s/pdb.yaml k8s/configmap.yaml k8s/ingress.yaml kit-files.txt; do
    [ -f "$g/$rel" ] || fail platform "missing gateway/$rel"
  done
  if [ -f "$g/k8s/deployment.yaml" ]; then
    grep -qE '^  replicas: 2$' "$g/k8s/deployment.yaml" || fail platform "gateway deployment.yaml: needs 'replicas: 2' (two or more, stateless apart from Redis)"
  fi
  # Secrets by reference only (AG-N-74 a): scripts/k8s-secret-refs.py.
  check_k8s_secret_refs platform_gateway "$g/k8s"
  [ $FAILS -eq $before ] && ok platform_gateway
}

# platform/tenant-registry/ (P51): the kit files it copies must equal the kit's, rendered with its kit-values.env
# (kit-files.txt lists them; a copy lives at its path without the layer prefix). The Keycloak overlay's two scripts
# and the four event JSON Schemas are byte copies; the catalog is a superset of the kit's. The Kubernetes rules are
# the audit service's (one writer, no owner credentials, secrets by reference), and the README names its contract.
# scripts/build-tenant-registry.sh does not run this part; check-skill.sh platform does.
check_platform_tenant_registry() {
  local before=$FAILS p=$S/platform/tenant-registry rel in dest line f schema
  [ -d "$p" ] || { fail platform "$p missing"; return; }
  [ -f scripts/build-tenant-registry.sh ] || fail platform "scripts/build-tenant-registry.sh missing"
  for rel in kit-values.env kit-files.txt settings.gradle build.gradle gradle/libs.versions.toml gradle/integration-test-suite.gradle \
             gradle/spotless.gradle config/checkstyle/checkstyle.xml compose/init-users.sql docker/context-db-bootstrap.sql \
             src/main/resources/application.properties src/main/resources/application-owner.properties \
             src/main/resources/logback-spring.xml src/main/resources/db/changelog/db.changelog-master.yaml \
             src/main/resources/db/changelog/create-registry-schema.sql src/main/resources/db/changelog/create-tenant-table.sql \
             src/main/resources/db/changelog/create-tenant-host-table.sql src/main/resources/db/changelog/create-tenant-step-table.sql \
             src/main/resources/db/changelog/create-migration-report-table.sql src/main/resources/db/changelog/create-command-result-table.sql \
             src/main/resources/db/changelog/create-tenant-history-table.sql src/main/resources/db/changelog/grant-runtime-user.sql; do
    [ -f "$p/$rel" ] || fail platform "missing tenant-registry/$rel"
  done
  [ -f "$p/kit-values.env" ] && [ -f "$p/kit-files.txt" ] || return
  # Kit drift: each listed file, rendered with kit-values.env, equals the copy.
  while IFS= read -r rel; do
    case $rel in ''|\#*) continue ;; esac
    in=$(printf '%s' "$rel" | sed -E 's#^(common/messaging|servlet/messaging|common|servlet)/##')
    case $in in
      src/main/*) dest=$in ;;
      *) fail platform "tenant-registry kit-files.txt: no destination for $rel"; continue ;;
    esac
    dest=$(printf '%s' "$dest" | GW_VALUES=$p/kit-values.env gateway_render)
    if [ ! -f "$p/$dest" ]; then
      fail platform "tenant-registry kit drift in ${dest#src/main/java/com/elioo/tenants/} (missing)"
    elif ! GW_VALUES=$p/kit-values.env gateway_render "$S/kit/$rel" | diff -q - "$p/$dest" >/dev/null 2>&1; then
      fail platform "tenant-registry kit drift in ${dest#src/main/java/com/elioo/tenants/}"
    fi
  done < "$p/kit-files.txt"
  # The Keycloak overlay's scripts the registry runs from its own image: byte copies.
  for f in apply-overlay.sh overlay-lib.sh; do
    cmp -s "$S/platform/keycloak/$f" "$p/overlay/$f" \
      || fail platform "tenant-registry overlay/$f is not a copy of platform/keycloak/$f"
  done
  # The four event JSON Schemas (R-C): byte copies of the kit's test resources, so producer and consumers never drift.
  for schema in platform.tenant.v1 platform.tenant-migration.v1 platform.tenant-command.v1 platform.tenant-command-result.v1; do
    cmp -s "$S/kit/common/tenancy/src/test/resources/tenancy/$schema.schema.json" "$p/src/main/resources/tenancy/$schema.schema.json" \
      || fail platform "tenant-registry $schema.schema.json is not a copy of kit/common/tenancy/src/test/resources/tenancy/$schema.schema.json"
  done
  # The registry keeps a hand copy of the kit's reserved-service-name refusal text: every literal of it must appear there.
  refusal=$(awk '/REFUSAL =/{on=1} on{print} on&&/;[[:space:]]*$/{exit}' "$S/kit/common/src/main/java/{{rootPath}}/core/config/ServiceNames.java" | grep -o '"[^"]*"')
  if [ -z "$refusal" ]; then
    fail platform "kit ServiceNames.REFUSAL literal not found"
  else
    while IFS= read -r lit; do
      grep -qF -- "$lit" "$p/src/main/java/com/elioo/tenants/config/RegistryProperties.java" \
        || fail platform "tenant-registry RegistryProperties lacks the kit's ServiceNames.REFUSAL text: $lit"
    done <<< "$refusal"
  fi
  # The catalog: every line of the kit's, unchanged, and the registry's own on top.
  if [ -f "$p/gradle/libs.versions.toml" ]; then
    while IFS= read -r line; do
      catalog_lines "$p/gradle/libs.versions.toml" | grep -qxF -- "$line" \
        || fail platform "tenant-registry catalog lacks the kit's line: $line"
    done < <(catalog_lines "$S/kit/common/gradle/libs.versions.toml")
  fi
  # The image, the compose stack and the documents (the registry's delivery), and the manifests: one writer, and never the
  # owner's credentials.
  for rel in Dockerfile .dockerignore compose.yml README.md GO-LIVE.md compose/tenant-registry.yaml compose/overlay.env \
             k8s/deployment.yaml k8s/service.yaml k8s/ingress-internal.yaml k8s/networkpolicy.yaml k8s/migrate-job.yaml \
             k8s/configmap.yaml; do
    [ -f "$p/$rel" ] || fail platform "missing tenant-registry/$rel"
  done
  [ -f tests/tenant-registry/up.sh ] || fail platform "tests/tenant-registry/up.sh missing"
  if [ -f "$p/k8s/deployment.yaml" ]; then
    grep -qE '^  replicas: 1$' "$p/k8s/deployment.yaml" || fail platform "tenant-registry deployment.yaml: needs 'replicas: 1' (one engine)"
    grep -qE '^    type: Recreate$' "$p/k8s/deployment.yaml" || fail platform "tenant-registry deployment.yaml: needs 'type: Recreate'"
    grep -q 'REGISTRY_DB_MIGRATION' "$p/k8s/deployment.yaml" && fail platform "tenant-registry deployment.yaml: the service never holds the owner's credentials"
    grep -q 'REGISTRY_CONFIG' "$p/k8s/deployment.yaml" || fail platform "tenant-registry deployment.yaml: REGISTRY_CONFIG (the mounted config file) is not set"
    for var in REGISTRY_OIDC_ISSUER_URI REGISTRY_CONSOLE_CLIENT_ID REGISTRY_CONSOLE_CLIENT_SECRET REGISTRY_COOKIE_SECURE REGISTRY_SESSION_IDLE \
               REGISTRY_JWT_ISSUER_URI REGISTRY_JWT_AUDIENCE; do
      grep -q "name: $var\$" "$p/k8s/deployment.yaml" || fail platform "tenant-registry deployment.yaml: $var is not set"
    done
  fi
  if [ -f "$p/k8s/migrate-job.yaml" ]; then
    grep -q 'REGISTRY_DB_MIGRATION_PASSWORD' "$p/k8s/migrate-job.yaml" || fail platform "tenant-registry migrate-job.yaml: the owner's password is not set"
  fi
  # Secrets by reference only (AG-N-74 a): scripts/k8s-secret-refs.py.
  check_k8s_secret_refs platform_tenant_registry "$p/k8s"
  # The README names what the other plans and the operators look for.
  if [ -f "$p/README.md" ]; then
    for phrase in platform-admin tenant_provisioner platform.tenant.v1 platform.tenant-command.v1; do
      grep -qF -- "$phrase" "$p/README.md" || fail platform "tenant-registry README.md does not mention $phrase"
    done
  fi
  [ $FAILS -eq $before ] && ok platform_tenant_registry
}

# A platform service's ErrorCode.java may differ from the kit's in its codes, never in the fields
# and constructor the kit's copied files call (e.g. getRetryAfterSeconds). Every field the kit's
# enum declares must be declared in each platform copy.
check_platform_error_codes() {
  local before=$FAILS kit f field
  kit=$S/kit/common/src/main/java/{{rootPath}}/core/validation/ErrorCode.java
  for f in "$S"/platform/flags-server/src/main/java/com/elioo/flags/core/validation/ErrorCode.java \
           "$S"/platform/audit/src/main/java/com/elioo/audit/core/validation/ErrorCode.java \
           "$S"/platform/tenant-registry/src/main/java/com/elioo/tenants/core/validation/ErrorCode.java \
           "$S"/platform/gateway/services/gateway/src/main/java/com/elioo/gateway/core/validation/ErrorCode.java; do
    [ -f "$f" ] || { fail platform "missing $f"; continue; }
    while IFS= read -r field; do
      grep -qE "^[[:space:]]+private final [A-Za-z]+ $field;" "$f" \
        || fail platform "${f#"$S"/} lacks the field '$field' the kit's ErrorCode declares"
    done < <(sed -nE 's/^[[:space:]]+private final [A-Za-z]+ ([A-Za-z]+);.*/\1/p' "$kit")
  done
  [ $FAILS -eq $before ] && ok platform_error_codes
}

# The demos' tenancy overlay (P51, R21): docker-compose.tenancy.yml laid over docker-compose.yml. The two demos' overlays
# differ only in their image lines, and what they mount (tenancy/, gateway/application-tenancy.yml) is the same in both.
# The Postgres init folder holds copies: each service's tenancy bootstrap.sql and the registry's context-db-bootstrap.sql.
# The tenants' create bodies are JSON (checked when jq is installed).
check_platform_demo_tenancy() {
  local d svc f
  for d in demo demo-servlet; do
    [ -f "$d/docker-compose.tenancy.yml" ] || { fail platform "$d/docker-compose.tenancy.yml missing"; continue; }
    for f in gateway/application-tenancy.yml tenancy/seed-tenants.sh tenancy/overlay.env tenancy/tenant-registry.yaml \
             tenancy/postgres-init/init-tenancy.sh tenancy/postgres-init/sql/hosp-databases.sql \
             tenancy/tenants/acme.json tenancy/tenants/beta.json tenancy/tenants/hosp.json tenancy/tenants/partner.json; do
      [ -f "$d/$f" ] || fail platform "$d/$f missing"
    done
    for svc in appointment reporting; do
      cmp -s "$d/services/$svc/src/main/resources/db/tenancy/bootstrap.sql" "$d/tenancy/postgres-init/sql/bootstrap-$svc.sql" \
        || fail platform "$d/tenancy/postgres-init/sql/bootstrap-$svc.sql is not a copy of services/$svc/src/main/resources/db/tenancy/bootstrap.sql"
    done
    cmp -s "$S/platform/tenant-registry/docker/context-db-bootstrap.sql" "$d/tenancy/postgres-init/sql/context-db-bootstrap.sql" \
      || fail platform "$d/tenancy/postgres-init/sql/context-db-bootstrap.sql is not a copy of platform/tenant-registry/docker/context-db-bootstrap.sql"
    grep -q "PASSWORD '" "$d/tenancy/postgres-init/sql/context-db-bootstrap.sql" \
      && fail platform "$d/tenancy/postgres-init/sql/context-db-bootstrap.sql writes a password: it takes it from -v PROVISIONER_PASSWORD"
    for f in "$d"/tenancy/seed-tenants.sh "$d"/tenancy/postgres-init/init-tenancy.sh; do
      [ -f "$f" ] || continue
      [ -x "$f" ] || fail platform "$f is not executable"
      bash -n "$f" 2>/dev/null || fail platform "bash -n failed: $f"
      grep -q '^set -u -o pipefail' "$f" || fail platform "$f lacks 'set -u -o pipefail'"
    done
    if command -v jq >/dev/null 2>&1; then
      for f in "$d"/tenancy/tenants/*.json; do
        [ -f "$f" ] && { jq -e 'type == "object" and (.id | type == "string") and (.name | type == "string")' "$f" >/dev/null 2>&1 \
          || fail platform "$f is not a tenant create body (JSON with id and name)"; }
      done
    else
      skip platform "jq not installed; $d/tenancy/tenants/*.json not checked"
    fi
  done
  [ -f demo/docker-compose.tenancy.yml ] && [ -f demo-servlet/docker-compose.tenancy.yml ] || return
  diff -q <(sed -E '/^[[:space:]]*image:/d' demo/docker-compose.tenancy.yml) \
          <(sed -E '/^[[:space:]]*image:/d' demo-servlet/docker-compose.tenancy.yml) >/dev/null \
    || fail platform "demo/ and demo-servlet/ docker-compose.tenancy.yml differ in more than their image lines"
  diff -rq demo/tenancy demo-servlet/tenancy >/dev/null 2>&1 \
    || fail platform "demo/tenancy and demo-servlet/tenancy differ (one overlay, laid over each demo)"
  cmp -s demo/gateway/application-tenancy.yml demo-servlet/gateway/application-tenancy.yml \
    || fail platform "demo/ and demo-servlet/ gateway/application-tenancy.yml differ"
}

# platform/analytics/k8s/prometheus-rules.yaml: the five alerts exist, and the slot alert matches both the
# postgres_exporter and the CloudNativePG metric names (R-M2). promtool, when installed, validates the file.
# The demos' copies of the analytics kit and templates equal what the skill renders (P52). Part one: appointment's kit-analytics
# files (the kit's common and stack folders, without tenancy/ and without MigrateAnalyticsIntegrationTest, which build-sample.sh
# patches) equal the kit with {{root}}, {{rootPath}}, {{schema}} and {{service}} replaced. Part two: the analytics service's
# template-rendered files equal the templates with tests/sample/values.env and tests/sample/analytics/service.env laid in
# (sources.yaml without its published: line, a demo changeset without its versioned --validCheckSum lines). A copy edited by hand
# in a demo fails here.
check_demo_analytics_drift() {
  local S=$S d stack layer k f rel dest t tf sub n kv args=() dst
  local appt_args=(-e 's|{{root}}|com.elioo.appointment|g' -e 's|{{rootPath}}|com/elioo/appointment|g'
                   -e 's|{{schema}}|appointment|g' -e 's|{{service}}|appointment|g')
  kv=$(mktemp)
  # service.env wins over values.env, as in build-sample.sh
  awk -F= '/^[A-Za-z_][A-Za-z_0-9-]*=/{a[$1]=substr($0,index($0,"=")+1)} END{for(k in a)print k "=" a[k]}' \
    tests/sample/values.env tests/sample/analytics/service.env > "$kv"
  while IFS='=' read -r k f; do args+=(-e "s|{{$k}}|$f|g"); done < "$kv"
  rm -f "$kv"
  for d in demo demo-servlet; do
    case $d in demo) stack=reactive ;; *) stack=servlet ;; esac
    n=0
    for layer in common "$stack"; do
      k=$S/kit/$layer/analytics
      [ -d "$k" ] || continue
      while IFS= read -r f; do
        f=${f#./}
        case $f in tenancy/*|*/MigrateAnalyticsIntegrationTest.java) continue ;; esac
        rel=${f//\{\{rootPath\}\}/com/elioo/appointment}
        case $f in
          identifying-columns.txt) dest=$d/services/appointment/src/test/resources/analytics/$f ;;
          gradle/*) dest=$d/$f ;;
          *) dest=$d/services/appointment/$rel ;;
        esac
        n=$((n + 1))
        [ -f "$dest" ] || { fail platform_analytics "$dest is missing (kit $layer/analytics/$f)"; continue; }
        sed "${appt_args[@]}" "$k/$f" | cmp -s - "$dest" \
          || fail platform_analytics "$dest differs from the kit's $layer/analytics/$f (rendered for appointment)"
      done < <(cd "$k" && find . -type f | sort)
    done
    [ $n -gt 0 ] || fail platform_analytics "no kit analytics files compared for $d"
    t=$S/templates/common/analytics
    while IFS= read -r tf; do
      tf=${tf#./}
      sub=$(printf '%s' "$tf" | sed "${args[@]}")
      case $tf in
        resources/analytics/sources.yaml)
          dst=$d/services/analytics/src/main/resources/analytics/sources.yaml
          [ -f "$dst" ] || { fail platform_analytics "$dst is missing"; continue; }
          diff <(sed "${args[@]}" "$t/$tf" | grep -v '^[[:space:]]*published:') <(grep -v '^[[:space:]]*published:' "$dst") >/dev/null \
            || fail platform_analytics "$dst differs from templates/common/analytics/$tf (the published: line aside)"
          ;;
        resources/db/changelog/analytics/*|resources/analytics.properties|test-resources/*)
          case $sub in
            resources/*) dst=$d/services/analytics/src/main/resources/${sub#resources/} ;;
            test-resources/*) dst=$d/services/analytics/src/test/resources/${sub#test-resources/} ;;
          esac
          [ -f "$dst" ] || { fail platform_analytics "$dst is missing"; continue; }
          # A demo's changeset may carry --validCheckSum lines its own databases need (GUIDE §10, F95): the
          # checksums of a text it applied before the template changed. A rendered service has no such past.
          # Only a versioned checksum is set aside: a demo's ANY would accept any edit, so it must differ here.
          sed "${args[@]}" "$t/$tf" | cmp -s - <(grep -vE '^--validCheckSum: [0-9]+:[0-9a-f]{32}$' "$dst") \
            || fail platform_analytics "$dst differs from templates/common/analytics/$tf (rendered with tests/sample/analytics/service.env)"
          ;;
        main/*.java|test/*.java)
          # the feature folders sit between the root and the layer: find the one file of that name
          dst=$(find "$d/services/analytics/src" -name "$(basename "$sub")" -not -path '*/build/*' 2>/dev/null)
          [ -n "$dst" ] && [ "$(printf '%s\n' "$dst" | wc -l)" -eq 1 ] \
            || { fail platform_analytics "$d/services/analytics: not exactly one $(basename "$sub") (template $tf)"; continue; }
          sed "${args[@]}" "$t/$tf" | cmp -s - "$dst" \
            || fail platform_analytics "$dst differs from templates/common/analytics/$tf (rendered with tests/sample/analytics/service.env)"
          ;;
      esac
    done < <(cd "$t" && find . -type f | sort)
  done
}

check_platform_analytics() {
  local before=$FAILS a=$S/platform/analytics f=$S/platform/analytics/k8s/prometheus-rules.yaml al expr rel c d own tmp rules
  for rel in README.md GO-LIVE.md render-connector.sh render_connector.py pull-allowlist.sh compose.yml \
             compose/init-analytics.sql compose/secrets/system.properties compose/secrets/sink.properties \
             k8s/analytics-cluster.yaml k8s/source-database-settings.yaml k8s/prometheus-rules.yaml \
             smt/build.gradle smt/settings.gradle tests/render-test.sh tests/pipeline.sh tests/pipeline-compose.yml \
             tests/golden/allowlist.yaml; do
    [ -f "$a/$rel" ] || fail platform_analytics "missing platform/analytics/$rel"
  done
  [ -f "$S/guide/19-analytics.md" ] || fail platform_analytics "missing guide/19-analytics.md"
  for rel in kit/common/analytics/identifying-columns.txt kit/common/analytics/gradle/analytics.gradle \
             kit/common/analytics/src/main/resources/db/analytics/bootstrap-analytics.sql; do
    [ -f "$S/$rel" ] || fail platform_analytics "missing $rel"
  done
  for rel in HmacHash KeepStoredValues TenantId SchemaCopy; do
    [ -f "$a/smt/src/main/java/com/elioo/analytics/smt/$rel.java" ] || fail platform_analytics "missing platform/analytics/smt/.../$rel.java"
  done
  compgen -G "$a/k8s/connectors/*.yaml" >/dev/null || fail platform_analytics "no platform/analytics/k8s/connectors/*.yaml"
  # Secrets by reference only (AG-N-74 a): the connectors' credentials are ${secrets:...} (k8s) or ${file:...} (the
  # demos' Connect bodies) references, and the CloudNativePG cluster's logins come from Secrets.
  check_k8s_secret_refs platform_analytics "$a/k8s" demo/analytics demo-servlet/analytics
  # Every script parses.
  while IFS= read -r c; do
    bash -n "$c" 2>/dev/null || fail platform_analytics "bash -n failed: ${c#"$S"/}"
  done < <(find "$a" "$S/platform/kafka/connect" -name '*.sh' -not -path '*/build/*' -not -path '*/.gradle/*' | sort)
  # The renderer against its golden files (needs Python 3 with PyYAML).
  if command -v python3 >/dev/null 2>&1 && python3 -I -c 'import yaml' >/dev/null 2>&1; then
    [ ! -f "$a/tests/render-test.sh" ] || bash "$a/tests/render-test.sh" >/dev/null 2>&1 || fail platform_analytics "tests/render-test.sh fails"
  else
    skip platform_analytics "render-test.sh needs python3 with PyYAML"
  fi
  # The demos' committed connector files equal a fresh render of their allowlist: the plain pair, the tenancy pair and the source of
  # the tenant's own database (tests/analytics/tenancy.env names its alias; its host is the demo's second Postgres).
  own=$(sed -n 's/^TENANT_OWN_DB_ALIAS=//p' tests/analytics/tenancy.env 2>/dev/null)
  local unset_render=(env -u CDC_DB_HOST -u CDC_DB_PORT -u CDC_DB_NAME -u ANALYTICS_DB_HOST -u KAFKA_BOOTSTRAP -u K8S_NAMESPACE -u CDC_SLOT_FAILOVER)
  for d in demo demo-servlet; do
    rel=$d/services/appointment/src/main/resources/analytics/allowlist.yaml
    [ -f "$rel" ] || { fail platform_analytics "missing $rel"; continue; }
    [ -f "$d/analytics/secrets/appointment.properties" ] || fail platform_analytics "missing $d/analytics/secrets/appointment.properties"
    # appointment's addendum is the kit's with its service name; the tenancy demo's database init runs a copy of it.
    cmp -s "$d/services/appointment/src/main/resources/db/analytics/bootstrap-analytics.sql" \
      <(sed 's/{{service}}/appointment/g' "$S/kit/common/analytics/src/main/resources/db/analytics/bootstrap-analytics.sql") \
      || fail platform_analytics "$d/services/appointment/.../db/analytics/bootstrap-analytics.sql is not the kit's bootstrap-analytics.sql for appointment"
    cmp -s "$d/services/appointment/src/main/resources/db/analytics/bootstrap-analytics.sql" \
      "$d/tenancy/postgres-init/sql/analytics-bootstrap-appointment.sql" \
      || fail platform_analytics "$d/tenancy/postgres-init/sql/analytics-bootstrap-appointment.sql is not a copy of services/appointment/.../db/analytics/bootstrap-analytics.sql"
    if command -v python3 >/dev/null 2>&1 && python3 -I -c 'import yaml' >/dev/null 2>&1; then
      tmp=$(mktemp -d)
      mkdir -p "$tmp/plain" "$tmp/tenancy"
      # The renderer reads its hosts from the environment: run it with none of them set (the committed files hold the defaults),
      # except the two the own-database source must set (its database's host and name).
      "${unset_render[@]}" "$a/render-connector.sh" "$rel" appointment appointment --out "$tmp/plain" >/dev/null 2>&1 \
        && "${unset_render[@]}" "$a/render-connector.sh" "$rel" appointment appointment --tenancy --out "$tmp/tenancy" >/dev/null 2>&1 \
        && "${unset_render[@]}" CDC_DB_HOST=hosp-postgres CDC_DB_NAME=appointment "$a/render-connector.sh" "$rel" appointment appointment --tenancy \
          --database "${own:-appointment-hosp}" --out "$tmp/tenancy" >/dev/null 2>&1 \
        || fail platform_analytics "render-connector.sh failed on $rel"
      diff -r "$tmp/plain" "$d/analytics/connectors" >/dev/null 2>&1 \
        || fail platform_analytics "$d/analytics/connectors is not a fresh render of $rel (render-connector.sh $rel appointment appointment)"
      diff -r "$tmp/tenancy" "$d/analytics/connectors-tenancy" >/dev/null 2>&1 \
        || fail platform_analytics "$d/analytics/connectors-tenancy is not a fresh render of $rel (--tenancy, and --tenancy --database ${own:-appointment-hosp} with CDC_DB_HOST=hosp-postgres CDC_DB_NAME=appointment)"
      rm -rf "$tmp"
    else
      skip platform_analytics "the re-render of $d's connector files needs python3 with PyYAML"
    fi
  done
  check_demo_analytics_drift
  # The identifying-column list names the columns the guide promises (P52).
  al=$S/kit/common/analytics/identifying-columns.txt
  if [ -f "$al" ]; then
    for c in full_name given_name family_name surname email phone mobile address notes date_of_birth; do
      grep -v '^#' "$al" | tr -s ' \t' '\n\n' | grep -qxF "$c" || fail platform_analytics "identifying-columns.txt lacks $c"
    done
  fi
  if [ ! -f "$f" ]; then fail platform_analytics "missing $f"; return; fi
  for a in AnalyticsConnectorNotRunning AnalyticsSlotWalRetained AnalyticsSinkLag AnalyticsRawStale AnalyticsReportRefreshFailing; do
    grep -qE "^[[:space:]]*- alert: $a\$" "$f" || fail platform_analytics "prometheus-rules.yaml: no alert $a"
  done
  expr=$(awk '/- alert: AnalyticsSlotWalRetained$/{f=1;next} /- alert: /{f=0} f && /^[[:space:]]*expr:/{e=1} f && /^[[:space:]]*(for|labels|annotations|keep_firing_for):/{e=0} f && e' "$f")
  printf '%s\n' "$expr" | grep -qE '(^|[^_[:alnum:]])pg_replication_slots_pg_wal_lsn_diff' \
    || fail platform_analytics "AnalyticsSlotWalRetained: no unprefixed pg_replication_slots_pg_wal_lsn_diff"
  printf '%s\n' "$expr" | grep -qF 'cnpg_pg_replication_slots_pg_wal_lsn_diff' \
    || fail platform_analytics "AnalyticsSlotWalRetained: no cnpg_pg_replication_slots_pg_wal_lsn_diff"
  if command -v promtool >/dev/null 2>&1; then
    # the file is a PrometheusRule resource; promtool wants the bare rule groups
    rules=$(mktemp)
    awk '/^spec:/{f=1;next} f' "$f" | sed 's/^  //' > "$rules"
    promtool check rules "$rules" >/dev/null || fail platform_analytics "promtool check rules failed"
    rm -f "$rules"
  else
    skip platform_analytics "promtool not installed; prometheus-rules.yaml not validated"
  fi
  [ $FAILS -eq $before ] && ok platform_analytics
}

# The demos' copies of kit files (R3-N-51): every kit file a demo service carries equals the kit, rendered for that
# service, except the differences scripts/sync-demo-copies.py lists with a reason (its ALLOWLIST), and a kit file a
# service lacks is listed there as absent. The script says what drifted; without --check it re-renders the copies.
check_demo_kit_copies() {
  local out line
  command -v python3 >/dev/null 2>&1 || { fail platform "python3 not found: the demos' kit copies are not checked"; return; }
  if out=$(python3 scripts/sync-demo-copies.py --check 2>&1); then
    ok demo_kit_copies
    return
  fi
  while IFS= read -r line; do
    [ -n "$line" ] && fail platform "demo kit copy: $line (fix: python3 scripts/sync-demo-copies.py)"
  done <<< "$out"
}

# A platform changeset always quotes the role a changelog parameter names ("${runtimeUser}"), so a name with a
# hyphen or capitals is taken exactly as written. Unquoted, a hyphen is a syntax error and capitals
# fold to lower case.
check_platform_quoted_roles() {
  local before=$FAILS hits h
  hits=$(find "$S/platform" -path '*/src/main/resources/db/changelog/*.sql' -exec grep -HnE '(TO|FROM)[[:space:]]+\$\{runtimeUser\}' {} + 2>/dev/null \
    | grep -vE ':[0-9]+:[[:space:]]*--[[:space:]]')
  [ -z "$hits" ] || while IFS= read -r h; do fail platform "unquoted \${runtimeUser} in a changeset: $h"; done <<< "$hits"
  [ $FAILS -eq $before ] && ok platform_quoted_roles
}

# --- changesets --------------------------------------------------------------
# An applied changeset is never edited in place (GUIDE §10, AG-N-64): its checksum would fail every database that applied
# the old text. scripts/changeset-guard.py compares each formatted SQL changeset under src/main/resources/ of the kit,
# the platform services and the demos with the merge base of HEAD and $CHANGELOG_BASE_REF (default origin/main, else
# main); a changed or deleted one fails unless its header carries --validCheckSum:. New changesets and files pass.
# templates/ is not guarded: a template is rendered once into a new service and changes no applied changeset. Without
# a base ref (a shallow clone) the comparison is skipped.
check_changesets() {
  local before=$FAILS out rc line
  command -v python3 >/dev/null 2>&1 || { fail changesets "python3 not found: applied changesets are not compared"; return; }
  out=$(python3 -I scripts/changeset-guard.py "$S/kit" "$S/platform" demo demo-servlet 2>&1); rc=$?
  case $rc in
    0) ;;
    3) skip changesets "${out#note: }" ;;
    *) while IFS= read -r line; do [ -n "$line" ] && fail changesets "$line"; done <<< "$out" ;;
  esac
  [ $FAILS -eq $before ] && ok changesets
}

# --- selftest ----------------------------------------------------------------
# The guards above that a clean tree cannot prove: each test script builds fixtures that must fail and must pass.
check_selftest() {
  local before=$FAILS t out line
  for t in scripts/test-changeset-guard.sh scripts/test-junit-results-guard.sh scripts/test-k8s-secret-refs.sh \
           scripts/test-audit-core-copies.sh; do
    # The k8s secret-reference test needs PyYAML, as the check it proves does: skipped without it.
    if [ "$t" = scripts/test-k8s-secret-refs.sh ] && ! python3 -I -c 'import yaml' >/dev/null 2>&1; then
      skip selftest "$t needs python3 with PyYAML"; continue
    fi
    out=$(bash "$t" 2>&1) && continue
    while IFS= read -r line; do
      case $line in FAIL*) fail selftest "$t: ${line#FAIL }" ;; esac
    done <<< "$out"
    [ $FAILS -eq $before ] && fail selftest "$t failed: $(printf '%s\n' "$out" | tail -1)"
  done
  [ $FAILS -eq $before ] && ok selftest
}

check_platform() {
  local before=$FAILS k8s=()
  check_demo_kit_copies
  # A k8s/ directory the kit or a demo adds is held to the same rule as the platform services' (AG-N-74 a).
  while IFS= read -r d; do k8s+=("$d"); done < <(find "$S/kit" demo demo-servlet -type d -name k8s -not -path '*/build/*' 2>/dev/null)
  [ ${#k8s[@]} -eq 0 ] || check_k8s_secret_refs platform "${k8s[@]}"
  check_platform_quoted_roles
  check_platform_error_codes
  check_platform_demo_tenancy
  check_platform_kafka
  check_platform_auth
  check_platform_audit
  check_platform_audit_core
  check_platform_flags_server
  check_platform_gateway
  check_platform_analytics
  check_platform_tenant_registry
  check_platform_python_probe
  [ $FAILS -eq $before ] && ok platform
}

# --- dispatch ----------------------------------------------------------------
[ "${1:-}" = --strict ] && { STRICT=1; shift; }
[ $# -ge 1 ] || { echo "usage: $0 [--strict] names|decisions|guide|templates|kit|skill|hygiene|platform|changesets|selftest|all ..." >&2; exit 2; }
for part in "$@"; do
  case $part in
    names|decisions|guide|templates|kit|skill|hygiene|platform|changesets|selftest|platform_gateway|platform_tenant_registry|platform_analytics|platform_audit_core) "check_$part" ;;
    all) for p in names decisions guide templates kit skill hygiene platform changesets selftest; do "check_$p"; done ;;
    *) echo "unknown part: $part" >&2; exit 2 ;;
  esac
done
[ $SKIPS -eq 0 ] || [ "$STRICT" = 1 ] || echo "note: $SKIPS check(s) skipped; --strict (or CHECK_SKILL_STRICT=1) makes a skip fail"
[ $FAILS -eq 0 ]
