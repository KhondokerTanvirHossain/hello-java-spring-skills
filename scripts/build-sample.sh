#!/usr/bin/env bash
# Proof harness for the elioo-java-style kit and templates.
#
# Renders skills/elioo-java-style/kit/{common,<stack>} + templates/{common,<stack>} +
# tests/sample/fixtures/<stack> into a real multi-module Gradle project under build/sample/ and
# builds it.
#
# Usage: bash scripts/build-sample.sh [--stack reactive|servlet] [--kit-only | --functional | --violation <rule> | --up | --demo-messaging | --demo-analytics | --analytics-service] [--messaging] [--audit] [--tenancy | --tenancy-rls] [--analytics]
#   --stack S        the stack to render (default reactive); before or after the mode
#   (no flag)        kit + one controller-style slice; ./gradlew build
#   --kit-only       the kit alone, as a new project on day one; ./gradlew build
#   --functional     the slice with the functional router/handler instead of the controller
#                    (reactive only)
#   --violation R    the slice plus tests/sample/violations/<stack>/R (else violations/common/R);
#                    succeeds only when the build FAILS and its output contains the text in
#                    the fixture's EXPECT
#   --up             builds the image and runs the compose smoke test (Task 10)
#   --demo-messaging renders nothing: runs tests/messaging/demo-smoke.sh on the stack's demo (demo/,
#                    or demo-servlet/ with --stack servlet), the messaging smoke of GUIDE §16 (spec
#                    §5.8) against its compose stack: Kafka, appointment and reporting
#   --demo-analytics renders nothing: runs tests/analytics/up.sh on the stack's demo, the analytics smoke of GUIDE §19
#                    (a booking reaches the report through Debezium, Kafka and the sink, within 150 s); with --tenancy
#                    it runs on the demo's tenancy overlay too (tenants' rows isolated)
#   --messaging      a modifier, with the default mode, --kit-only or --violation: the service also
#                    publishes or consumes (GUIDE §16). Lays down kit/common/messaging/ then
#                    kit/<stack>/messaging/ (the messaging/ prefix stripped), applies
#                    gradle/messaging.gradle, imports messaging.properties and includes the outbox
#                    changeset. With the slice (not --kit-only) it also lays down
#                    templates/{common,<stack>}/messaging/ like the plain templates, appends their
#                    messaging-include.yaml after the slice's include, and runs
#                    tests/sample/messaging/apply.sh, which turns the plain slice into a published one.
#                    Without it every messaging/ path is skipped. A violation fixture holding a file
#                    named MESSAGING turns it on by itself.
#   --audit          a modifier, with the default mode only; implies --messaging (audit rides the outbox).
#                    The slice also records an audit trail (GUIDE §17, accepted: P46): lays down
#                    templates/{common,<stack>}/audit/ like the messaging templates (the audit/ prefix
#                    stripped), then runs tests/sample/audit/apply.sh after messaging's, which wires the
#                    audit port into the service and its test and sets elioo.audit.enabled=true. Without
#                    it every audit/ path is skipped, and no plain or --messaging render holds an Audit class.
#   --tenancy        a modifier, with the default mode, --kit-only or --violation (and beside --audit or --analytics),
#                    with --analytics-service (its identity-only tenancy, R18) and with --demo-analytics (the demo's
#                    tenancy overlay); implies --messaging
#                    (tenancy rides the outbox and Kafka). Multi-tenancy (P51): lays down kit/common/tenancy/ then
#                    kit/<stack>/tenancy/ (the tenancy/ prefix stripped), applies gradle/tenancy.gradle and
#                    imports tenancy.properties beside messaging.properties. A layer path listed in its REPLACES
#                    may overwrite a kit file; any other existing path is an error; every path in its REMOVES is
#                    deleted (the master changelog among them); neither list is copied. After messaging's and
#                    audit's apply.sh it runs tests/sample/tenancy/apply.sh, which moves the slice's tables to the
#                    tenant changelog and puts the slice's use cases in tenant transactions. Without it every
#                    tenancy/ path is skipped. A violation fixture holding a file named TENANCY turns it on by itself.
#                    It also lays down templates/{common,<stack>}/tenancy/ (the ref read example: the DeviceModel
#                    entity, port, adapter and test) like the messaging templates, and appends their ref-include.yaml
#                    to the kit's empty db.changelog-ref.yaml.
#   --tenancy-rls    a modifier, with the default mode or --kit-only; implies --messaging. Identity-only tenancy
#                    (elioo.tenancy.isolation=rls, R20): lays down the tenancy layer as --tenancy does, but copies no
#                    file its REPLACES lists, deletes nothing its REMOVES lists (the master changelog stays) and runs no
#                    tests/sample/tenancy/apply.sh; nor the tenancy templates (the ref example needs the tenant data
#                    path). The rendered tenancy.properties defaults to isolation=rls and loses its isolation=schema
#                    block (the platform tables and the pools per database). Both lay-downs are one function,
#                    lay_tenancy_layer <svc> <stack> schema|rls.
#   --analytics      a modifier, with the default mode or --violation. Analytics through CDC (P52): lays down
#                    kit/common/analytics/ then kit/<stack>/analytics/ (the analytics/ prefix stripped; its
#                    identifying-columns.txt goes to src/test/resources/analytics/), applies gradle/analytics.gradle,
#                    and puts tests/sample/analytics/allowlist.yaml and allowlist.lock into
#                    src/main/resources/analytics/. Without it every analytics/ path is skipped, and no plain render
#                    holds an Analytics class. A violation fixture holding a file named ANALYTICS turns it on by itself.
#                    analytics/tenancy/ paths (what needs both layers) are laid down, without that folder, only with
#                    --tenancy (schema isolation). The heartbeat table is included from the service's master changelog;
#                    with --tenancy, from plan 1's platform master instead, followed by its row-level-security changeset.
#   --analytics-service  renders the analytics service kind (P52) instead of the slice: the kit, then
#                    templates/{common,<stack>}/analytics/ (the analytics/ prefix stripped) with
#                    tests/sample/analytics/service.env laid over values.env. No plain slice, no fixtures, no kit
#                    messaging or analytics layer. Appends analytics-include.yaml to the master changelog and
#                    joins analytics.properties to the one spring.config.import line. The kit's own
#                    LiquibaseMigrationTest is removed: it runs the changelog as the container's superuser, where the
#                    roles init-analytics.sql creates do not exist; AnalyticsSchemaIntegrationTest runs it as
#                    migrator_analytics instead. The kit's other integration tests get the init script on their
#                    Postgres container, run Liquibase as migrator_analytics (with --tenancy, where Liquibase does not run at
#                    start-up, the rendered TestTenancy.prepare applies the changelog as migrator_analytics) and the service as app_analytics, and
#                    never start the refresh job (a day's interval); the two that create probe tables
#                    (integration/base, integration/idempotency) and the migrate-deploy test (integration/migrate,
#                    which runs the changelog as the container's superuser) are removed:
#                    AnalyticsMigrateDeployIntegrationTest deploys as the migrator on a database it owns instead.
#                    With --tenancy (R18, identity only) the messaging layer (the tenant-removed listener consumes
#                    Kafka) and the tenancy layer in its rls mode (lay_tenancy_layer <svc> <stack> rls) are laid
#                    down, and the Liquibase context defaults to tenancy.
# common/ is laid down first, then <stack>/; a path in both is an error, not an override.
# Logs: build/sample-logs/<stack>-<mode>[-<rule>][-messaging[-audit]][-tenancy|-tenancy-rls][-analytics].log.
# A green build is read once more (AG-N-75): every suite ran a test, and each skipped test is one EXPECTED_SKIPS (below)
# expects of the render; the ok line carries tests=<n> skipped=<m>. --violation and --up are not read.
# Exit 0 on success; otherwise "FAIL sample: <reason>" and the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker, perl and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SKILL=$REPO/skills/elioo-java-style
SAMPLE_SRC=$REPO/tests/sample
OUT=$REPO/build/sample
LOGS=$REPO/build/sample-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

STACK=reactive
MODE=full
RULE=""
MESSAGING=0
AUDIT=0
TENANCY=0
ANALYTICS=0
ISOLATION=schema
usage() { echo "usage: $0 [--stack reactive|servlet] [--kit-only|--functional|--violation <rule>|--up|--demo-messaging|--demo-analytics|--analytics-service] [--messaging] [--audit] [--tenancy|--tenancy-rls] [--analytics]" >&2; exit 2; }
set_mode() { [ "$MODE" = full ] || usage; MODE=$1; }
MESSAGING_FLAG=0
while [ $# -gt 0 ]; do
  case $1 in
    --stack) [ $# -ge 2 ] || usage; STACK=$2; shift 2
             case $STACK in reactive|servlet) ;; *) usage ;; esac ;;
    --kit-only) set_mode kit-only; shift ;;
    --functional) set_mode functional; shift ;;
    --violation) set_mode violation; [ $# -ge 2 ] && [ -n "$2" ] || usage; RULE=$2; shift 2 ;;
    --up) set_mode up; shift ;;
    --demo-messaging) set_mode demo-messaging; shift ;;
    --demo-analytics) set_mode demo-analytics; shift ;;
    --analytics-service) set_mode analytics-service; shift ;;
    --messaging) MESSAGING=1; MESSAGING_FLAG=1; shift ;;
    --audit) AUDIT=1; MESSAGING=1; shift ;;
    --tenancy) [ "$ISOLATION" = schema ] || usage; TENANCY=1; MESSAGING=1; shift ;;
    --tenancy-rls) [ "$TENANCY" = 0 ] || usage; TENANCY=1; ISOLATION=rls; MESSAGING=1; shift ;;
    --analytics) ANALYTICS=1; shift ;;
    *) usage ;;
  esac
done
if [ "$MODE" = functional ] && [ "$STACK" != reactive ]; then
  echo "$0: --functional is reactive only (the servlet stack has no functional router)" >&2; exit 2
fi

# The violation fixture is found before the layout: one holding MESSAGING needs the messaging layer.
V=""
if [ "$MODE" = violation ]; then
  # The stack's own fixture first; a rule both stacks share has one under common/.
  V=$SAMPLE_SRC/violations/$STACK/$RULE
  [ -d "$V" ] || V=$SAMPLE_SRC/violations/common/$RULE
  [ -f "$V/MESSAGING" ] && MESSAGING=1
  [ -f "$V/TENANCY" ] && { TENANCY=1; MESSAGING=1; }
  [ -f "$V/ANALYTICS" ] && ANALYTICS=1
fi
if [ "$MODE" = demo-analytics ]; then
  # --tenancy here is the demo's tenancy overlay (docker-compose.tenancy.yml); --messaging, --audit, --analytics and --tenancy-rls mean nothing.
  [ "$MESSAGING_FLAG" = 0 ] && [ "$AUDIT" = 0 ] && [ "$ANALYTICS" = 0 ] && [ "$ISOLATION" = schema ] \
    || { echo "$0: --demo-analytics takes --stack and --tenancy only" >&2; exit 2; }
  MESSAGING=0   # --tenancy implied it; the smoke's log name carries the tenancy only
fi
if [ "$MODE" = analytics-service ]; then
  # --tenancy implies --messaging (the tenant-removed listener consumes Kafka): that one is allowed, no other.
  [ "$MESSAGING" = "$TENANCY" ] && [ "$AUDIT" = 0 ] && [ "$ANALYTICS" = 0 ] && [ "$ISOLATION" = schema ] \
    || { echo "$0: --analytics-service takes no --messaging, --audit, --analytics or --tenancy-rls (it renders no slice; --tenancy is its identity-only tenancy)" >&2; exit 2; }
fi
case $MODE in
  full|kit-only|violation) ;;
  *) [ "$MESSAGING" = 0 ] || [ "$MODE" = analytics-service ] || [ "$MODE" = demo-analytics ] || { echo "$0: --messaging goes with the default mode, --kit-only or --violation" >&2; exit 2; } ;;
esac
[ "$AUDIT" = 0 ] || [ "$MODE" = full ] || { echo "$0: --audit goes with the default mode only" >&2; exit 2; }
[ "$ANALYTICS" = 0 ] || [ "$MODE" = full ] || [ "$MODE" = violation ] \
  || { echo "$0: --analytics goes with the default mode or --violation" >&2; exit 2; }
if [ "$ISOLATION" = rls ]; then
  case $MODE in full|kit-only) ;; *) echo "$0: --tenancy-rls goes with the default mode or --kit-only" >&2; exit 2 ;; esac
  [ "$AUDIT" = 0 ] || { echo "$0: --tenancy-rls does not go with --audit" >&2; exit 2; }
fi
MSG_SUFFIX=""
[ "$MESSAGING" = 1 ] && MSG_SUFFIX=messaging
[ "$AUDIT" = 1 ] && MSG_SUFFIX=messaging-audit
TEN_SUFFIX=""
[ "$TENANCY" = 1 ] && TEN_SUFFIX=tenancy
ANA_SUFFIX=""
[ "$ANALYTICS" = 1 ] && ANA_SUFFIX=analytics
[ "$ISOLATION" = rls ] && TEN_SUFFIX=tenancy-rls
# The analytics service's tenancy is identity only (R18): the tenancy layer is laid down in its rls mode.
[ "$MODE" = analytics-service ] && [ "$TENANCY" = 1 ] && ISOLATION=rls

mkdir -p "$LOGS"
LOG=$LOGS/$STACK-$MODE${RULE:+-$RULE}${MSG_SUFFIX:+-$MSG_SUFFIX}${TEN_SUFFIX:+-$TEN_SUFFIX}${ANA_SUFFIX:+-$ANA_SUFFIX}.log
: > "$LOG"
fail() { echo "FAIL sample: $1"; echo "      log: $LOG"; exit 1; }

# The demos carry their own build and compose stack: nothing is rendered.
if [ "$MODE" = demo-analytics ]; then
  DEMO=demo
  [ "$STACK" = servlet ] && DEMO=demo-servlet
  TEN_ARG=(); PLUS=""
  [ "$TENANCY" = 1 ] && { TEN_ARG=(--tenancy); PLUS="+tenancy"; }
  bash "$REPO/tests/analytics/up.sh" "$REPO/$DEMO" ${TEN_ARG[@]+"${TEN_ARG[@]}"} >>"$LOG" 2>&1 || {
    grep -E '^(==|FAIL)' "$LOG" | tail -3
    fail "analytics smoke failed ($DEMO$PLUS)"
  }
  echo "ok   demo-analytics ($STACK$PLUS)"
  exit 0
fi
if [ "$MODE" = demo-messaging ]; then
  DEMO=demo
  [ "$STACK" = servlet ] && DEMO=demo-servlet
  bash "$REPO/tests/messaging/demo-smoke.sh" "$REPO/$DEMO" >>"$LOG" 2>&1 || {
    grep -E '^(==|FAIL)' "$LOG" | tail -3
    fail "messaging smoke failed ($DEMO)"
  }
  echo "ok   demo-messaging ($STACK)"
  exit 0
fi

KIT=$SKILL/kit
TPL=$SKILL/templates
[ -d "$KIT/common" ] || fail "no kit/common"
[ -d "$KIT/$STACK" ] || fail "no kit/$STACK yet"
if [ "$MODE" != kit-only ]; then
  [ -d "$TPL/$STACK" ] || fail "no templates/$STACK yet"
  [ -d "$SAMPLE_SRC/fixtures/$STACK" ] || fail "no tests/sample/fixtures/$STACK yet"
fi

# --- placeholder values ----------------------------------------------------------
# values.env: key=value per line; keys may contain '-' (table-kebab).
KEYS=()
VALS=()
while IFS='=' read -r k v; do
  case $k in ''|\#*) continue ;; esac
  KEYS+=("$k"); VALS+=("$v")
done < "$SAMPLE_SRC/values.env"
VALUES_FILE=$SAMPLE_SRC/values.env
# The analytics service kind: its own values win over the sample slice's, in the shell and in the files.
if [ "$MODE" = analytics-service ]; then
  [ -f "$SAMPLE_SRC/analytics/service.env" ] || fail "no tests/sample/analytics/service.env"
  while IFS='=' read -r k v; do
    case $k in ''|\#*) continue ;; esac
    for i in "${!KEYS[@]}"; do [ "${KEYS[$i]}" = "$k" ] && { unset 'KEYS[i]' 'VALS[i]'; }; done
    KEYS+=("$k"); VALS+=("$v")
  done < "$SAMPLE_SRC/analytics/service.env"
  VALUES_FILE=$LOGS/values-$STACK-analytics-service.env
  cat "$SAMPLE_SRC/values.env" "$SAMPLE_SRC/analytics/service.env" > "$VALUES_FILE"
fi
val() { local i; for i in "${!KEYS[@]}"; do [ "${KEYS[$i]}" = "$1" ] && { echo "${VALS[$i]}"; return; }; done; echo ""; }

ROOT_PATH=$(val rootPath)
FEATURE=$(val feature)
SERVICE=$(val service)
SVC=$OUT/services/$SERVICE

# Replaces every {{key}} in a string.
render_str() {
  local s=$1 i
  for i in "${!KEYS[@]}"; do s=${s//"{{${KEYS[$i]}}}"/${VALS[$i]}}; done
  printf '%s' "$s"
}

# Copies one file to a destination path, creating directories.
put() { mkdir -p "$(dirname "$2")"; cp "$1" "$2"; }

# Every file under a layer folder, relative to it (no build output, no Finder litter).
files_in() {
  (cd "$1" && find . -type f ! -name .DS_Store ! -path '*/build/*' ! -path '*/.gradle/*' | sed 's|^\./||' | sort)
}

# common/ and <stack>/ are one tree split in two: a path in both would make one silently win.
no_overlap() {
  local dup
  dup=$(comm -12 <(files_in "$1/common") <(files_in "$1/$STACK") | head -1)
  [ -z "$dup" ] || fail "$(basename "$1")/common and $(basename "$1")/$STACK both have $dup"
}

# --- lay out the project -----------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT"

# One kit file to its destination; $1 is the folder it is read from, $2 its path there.
place_kit_file() {
  local src=$1/$2 rel=$2
  case $rel in
    gradle/settings.gradle)      put "$src" "$OUT/settings.gradle" ;;
    gradle/build.gradle)         put "$src" "$OUT/build.gradle" ;;
    gradle/service.build.gradle) put "$src" "$SVC/build.gradle" ;;
    gradle/*|config/*|.github/*|Dockerfile|docker-compose.yml) put "$src" "$OUT/$rel" ;;
    src/*)                       put "$src" "$SVC/$(render_str "$rel")" ;;
    *) fail "kit file with no destination: ${src#"$KIT"/}" ;;
  esac
}

# Kit, per kit/README.md "What goes where": common/ first, then the stack's folder. messaging/ is
# the opt-in layer (GUIDE §16), laid down below only with --messaging.
no_overlap "$KIT"
for layer in common "$STACK"; do
  while IFS= read -r rel; do
    case $rel in
      messaging/*|tenancy/*|analytics/*) continue ;;
      *) place_kit_file "$KIT/$layer" "$rel" ;;
    esac
  done < <(files_in "$KIT/$layer")
done

MASTER=$SVC/src/main/resources/db/changelog/db.changelog-master.yaml

# Puts a properties file on the one spring.config.import line of application.properties (a second line would override
# the first, so the first would be silently dropped); with no line yet, writes one. $1 is application.properties,
# $2 the file's name on the classpath.
join_config_import() {
  if grep -q '^spring\.config\.import=' "$1"; then
    FILE=$2 perl -pi -e 's|^(spring\.config\.import=.*)$|$1,classpath:$ENV{FILE}|' "$1"
  else
    printf '\nspring.config.import=classpath:%s\n' "$2" >> "$1"
  fi
  [ "$(grep -c '^spring\.config\.import=' "$1")" = 1 ] && grep -q "^spring\.config\.import=.*classpath:$2\(,\|\$\)" "$1" \
    || fail "$1: $2 is not on the one spring.config.import line"
}

# Messaging (kit/README.md "What goes where", GUIDE §16): the same paths without messaging/, then
# the service build applies messaging.gradle, application.properties imports messaging.properties
# and the master changelog includes the outbox table. A messaging file never replaces a kit file.
if [ "$MESSAGING" = 1 ]; then
  for layer in common "$STACK"; do
    [ -d "$KIT/$layer/messaging" ] || continue
    while IFS= read -r rel; do
      case $rel in
        src/*) dest=$SVC/$(render_str "$rel") ;;
        *) dest=$OUT/$rel ;;
      esac
      [ ! -e "$dest" ] || fail "kit $layer/messaging/$rel would replace a kit file"
      place_kit_file "$KIT/$layer/messaging" "$rel"
    done < <(files_in "$KIT/$layer/messaging")
  done
  printf '\napply from: rootProject.file('"'"'gradle/messaging.gradle'"'"')\n' >> "$SVC/build.gradle"
  printf '\nspring.config.import=classpath:messaging.properties\n' >> "$SVC/src/main/resources/application.properties"
  printf '  - include:\n      file: db/changelog/create-outbox-event-table.sql\n' >> "$MASTER"
fi

# Tenancy (P51): the same paths without tenancy/, after messaging's. A tenancy file never replaces a
# kit file, except a path listed in the common layer's REPLACES; every path in REMOVES is deleted; neither
# list is copied. The service build applies tenancy.gradle and application.properties imports
# tenancy.properties on the line messaging wrote (a second spring.config.import would override the first).
# With rls (identity-only tenancy, R20) a REPLACES path is not copied (the kit's own file stays), nothing is
# removed (the master changelog stays), and the rendered tenancy.properties defaults to isolation=rls without
# its isolation=schema block (tenancy.properties outranks application.properties, so the default is set there).
# $1 is the service's directory (its build.gradle and src/), $2 the stack, $3 schema or rls.
lay_tenancy_layer() {
  local SVC=$1 stack=$2 isolation=$3 layer rel dest replaces="" removes=""
  case $isolation in schema|rls) ;; *) fail "lay_tenancy_layer: isolation must be schema or rls, not '$isolation'" ;; esac
  [ -f "$KIT/common/tenancy/REPLACES" ] && replaces=$(grep -v '^#' "$KIT/common/tenancy/REPLACES")
  [ -f "$KIT/common/tenancy/REMOVES" ] && removes=$(grep -v '^#' "$KIT/common/tenancy/REMOVES")
  for layer in common "$stack"; do
    [ -d "$KIT/$layer/tenancy" ] || continue
    while IFS= read -r rel; do
      case $rel in REMOVES|REPLACES) continue ;; esac
      case $rel in
        src/*) dest=$SVC/$(render_str "$rel") ;;
        *) dest=$OUT/$rel ;;
      esac
      if printf '%s\n' "$replaces" | grep -qxF "$rel"; then
        [ "$isolation" = rls ] && continue
      elif [ -e "$dest" ]; then
        fail "kit $layer/tenancy/$rel would replace a kit file"
      fi
      place_kit_file "$KIT/$layer/tenancy" "$rel"
    done < <(files_in "$KIT/$layer/tenancy")
  done
  # A REMOVES line is a kit path, relative to kit/common/, as the layer's paths are.
  if [ "$isolation" = schema ]; then
    while IFS= read -r rel; do
      [ -n "$rel" ] || continue
      case $rel in
        src/*) rm -f "$SVC/$(render_str "$rel")" ;;
        *) rm -f "$OUT/$rel" ;;
      esac
    done <<< "$removes"
  fi
  printf '\napply from: rootProject.file('"'"'gradle/tenancy.gradle'"'"')\n' >> "$SVC/build.gradle"
  perl -pi -e 's|^spring\.config\.import=classpath:messaging\.properties$|spring.config.import=classpath:messaging.properties,classpath:tenancy.properties|' \
    "$SVC/src/main/resources/application.properties"
  grep -qx 'spring.config.import=classpath:messaging.properties,classpath:tenancy.properties' "$SVC/src/main/resources/application.properties" \
    || fail "application.properties has no messaging import line to extend with tenancy.properties"
  if [ "$isolation" = rls ]; then
    # Every "--- isolation=schema only" block of the layer's properties files goes (the platform tables, the pools per
    # database), and tenancy.properties defaults to rls.
    local props=$SVC/src/main/resources/tenancy.properties file
    grep -qx 'elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:schema}' "$props" \
      && grep -qx '# --- end isolation=schema only' "$props" \
      || fail "tenancy.properties has no isolation default or no isolation=schema block to render for rls"
    while IFS= read -r file; do
      # Blank lines are held until a kept line follows, so no block leaves one at the end. A block left open at the end
      # of the file fails the lay-down.
      perl -ni -e '
        if (/^# --- isolation=schema only/) { $skip = 1; $blank = "" }
        if ($skip) { $skip = 0 if /^# --- end isolation=schema only$/; next }
        if (/^\s*$/) { $blank .= $_; next }
        print $blank, $_;
        $blank = "";
        END { $? = 3 if $skip }
        ' "$file" || fail "${file#"$SVC"/}: an isolation=schema only block has no end marker"
      # Nothing of the tenant data path may survive the rewrite: a marker the pattern missed, or a platform database.
      ! grep -nE '^# --- (end )?isolation=schema only|^[[:space:]]*elioo\.tenancy\.platform-database' "$file" >>"$LOG" \
        || fail "${file#"$SVC"/}: an isolation=schema only marker or elioo.tenancy.platform-database is left in the rls render"
    done < <(for layer in common "$stack"; do
               [ -d "$KIT/$layer/tenancy" ] && files_in "$KIT/$layer/tenancy" | grep '^src/.*\.properties$' \
                 | while IFS= read -r rel; do printf '%s\n' "$SVC/$(render_str "$rel")"; done
             done)
    perl -pi -e 's/^elioo\.tenancy\.isolation=\$\{ELIOO_TENANCY_ISOLATION:schema\}$/elioo.tenancy.isolation=\${ELIOO_TENANCY_ISOLATION:rls}/' "$props"
    grep -qx 'elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:rls}' "$props" || fail "tenancy.properties: isolation not set to rls"
  fi
}
if [ "$TENANCY" = 1 ]; then
  lay_tenancy_layer "$SVC" "$STACK" "$ISOLATION"
fi

# Analytics (P52): the same paths without analytics/, after tenancy's. identifying-columns.txt is the one file
# outside the kit's folders: it goes to the test resources. The service build applies analytics.gradle, and
# the sample's allowlist and lock are published beside the code. An analytics file never replaces a kit file.
if [ "$ANALYTICS" = 1 ]; then
  for layer in common "$STACK"; do
    [ -d "$KIT/$layer/analytics" ] || continue
    while IFS= read -r rel; do
      # analytics/tenancy/ holds what needs both layers (a test that deploys analytics over tenant schemas): it is laid
      # down, without that folder, only with schema-isolated tenancy.
      from=$KIT/$layer/analytics
      case $rel in
        tenancy/*)
          { [ "$TENANCY" = 1 ] && [ "$ISOLATION" = schema ]; } || continue
          from=$from/tenancy
          rel=${rel#tenancy/} ;;
      esac
      case $rel in
        identifying-columns.txt) dest=$SVC/src/test/resources/analytics/$rel ;;
        src/*) dest=$SVC/$(render_str "$rel") ;;
        *) dest=$OUT/$rel ;;
      esac
      [ ! -e "$dest" ] || fail "kit $layer/analytics/$rel would replace a kit file"
      case $rel in
        identifying-columns.txt) put "$from/$rel" "$dest" ;;
        *) place_kit_file "$from" "$rel" ;;
      esac
    done < <(files_in "$KIT/$layer/analytics")
  done
  [ -d "$SAMPLE_SRC/analytics" ] || fail "no tests/sample/analytics"
  put "$SAMPLE_SRC/analytics/allowlist.yaml" "$SVC/src/main/resources/analytics/allowlist.yaml"
  put "$SAMPLE_SRC/analytics/allowlist.lock" "$SVC/src/main/resources/analytics/allowlist.lock"
  printf '\napply from: rootProject.file('"'"'gradle/analytics.gradle'"'"')\n' >> "$SVC/build.gradle"
  # analytics.properties joins the one spring.config.import line (a second line would override the first).
  APP_PROPS=$SVC/src/main/resources/application.properties
  join_config_import "$APP_PROPS" analytics.properties
  # With tenancy (schema isolation) the heartbeat table is included from plan 1's platform master, laid down above, then
  # its row-level-security changeset: the platform schema is the DBA's there (plan 1's bootstrap creates it), so no
  # schema changeset. Without tenancy, and with identity-only tenancy (rls: the service's own master
  # stays), there is no platform/ master: the service's own master creates the schema, then the table, and nothing
  # enables row-level security.
  if [ "$TENANCY" = 1 ] && [ "$ISOLATION" = schema ]; then
    PLATFORM_MASTER=$SVC/src/main/resources/db/changelog/platform/db.changelog-platform.yaml
    [ -f "$PLATFORM_MASTER" ] || fail "no platform/db.changelog-platform.yaml to include the CDC heartbeat in"
    printf '  - include:\n      file: db/changelog/platform/create-cdc-heartbeat-table.sql\n  - include:\n      file: db/changelog/platform/enable-cdc-heartbeat-row-level-security.sql\n' >> "$PLATFORM_MASTER"
  else
    printf '  - include:\n      file: db/changelog/platform/create-platform-schema.sql\n  - include:\n      file: db/changelog/platform/create-cdc-heartbeat-table.sql\n' >> "$MASTER"
  fi
fi

JAVA_SLICE=$SVC/src/main/java/$ROOT_PATH/$FEATURE

# One template file to its destination (templates/README.md "Files"); $2 is its path under its
# layer folder (and under messaging/ for a messaging template), $3 names it in an error.
TPL_NO_REPLACE=0
put_template() {
  [ "$TPL_NO_REPLACE" = 0 ] || [ ! -e "$2" ] || fail "template $3 would replace ${2#"$OUT"/}"
  put "$1" "$2"
}
place_template() {
  local src=$1 rel=$2 name=$3 out_rel
  out_rel=$(render_str "$rel")
  case $rel in
    main/adapter/in/controller/*) [ "$MODE" = functional ] && return; put_template "$src" "$JAVA_SLICE/${out_rel#main/}" "$name" ;;
    main/*)       put_template "$src" "$JAVA_SLICE/${out_rel#main/}" "$name" ;;
    functional/*) [ "$MODE" = functional ] || return; put_template "$src" "$JAVA_SLICE/${out_rel#functional/}" "$name" ;;
    test/adapter/in/controller/*) [ "$MODE" = functional ] && return; put_template "$src" "$SVC/src/test/java/$ROOT_PATH/$FEATURE/${out_rel#test/}" "$name" ;;
    test/*)       put_template "$src" "$SVC/src/test/java/$ROOT_PATH/$FEATURE/${out_rel#test/}" "$name" ;;
    test-resources/*) put_template "$src" "$SVC/src/test/resources/${out_rel#test-resources/}" "$name" ;;
    integrationTest/*) put_template "$src" "$SVC/src/integrationTest/java/$ROOT_PATH/integration/$FEATURE/${out_rel#integrationTest/}" "$name" ;;
    # Appended below, after the fixtures' tables.
    resources/db/changelog/master-include.yaml|resources/db/changelog/messaging-include.yaml|resources/db/changelog/analytics-include.yaml|resources/db/changelog/ref/ref-include.yaml) : ;;
    resources/*)  put_template "$src" "$SVC/src/main/${out_rel}" "$name" ;;
    *) fail "template with no destination: $name" ;;
  esac
}

# Templates, per templates/README.md "Files": common/ first, then the stack's folder. The analytics service
# kind renders no slice: only its own templates/{common,<stack>}/analytics/ (below).
if [ "$MODE" = analytics-service ]; then
  # An analytics template never replaces another. The stack's folder may not exist yet: the common files alone
  # then render, and the build fails only on what the stack's classes would supply.
  TPL_NO_REPLACE=1
  # analytics/tenancy/ holds the files only a service with tenancy has (the tenant-removal listener and its use case,
  # the row-level-security and removal tests): laid down without that prefix with --tenancy, left out otherwise (the
  # listener needs the messaging layer, which only --tenancy brings).
  while IFS= read -r lrel; do
    layer=${lrel%%/*}
    rel=${lrel#*/}
    case $rel in
      tenancy/*) [ "$TENANCY" = 1 ] || continue; dest=${rel#tenancy/} ;;
      *) dest=$rel ;;
    esac
    place_template "$TPL/$layer/analytics/$rel" "$dest" "$layer/analytics/$rel"
  done < <(for layer in common "$STACK"; do
             [ -d "$TPL/$layer/analytics" ] && files_in "$TPL/$layer/analytics" | sed "s|^|$layer/|"
           done)
  TPL_NO_REPLACE=0
  # The kit's changelog test runs the changelog as the container's superuser, where the roles do not exist.
  rm -f "$SVC/src/integrationTest/java/$ROOT_PATH/integration/LiquibaseMigrationTest.java"
  # The kit's integration tests boot the service on a throwaway Postgres whose container runs the init script, which
  # creates the logins before the changelog runs. On the reactive stack the base then wires the two logins a deploy
  # has: Liquibase runs as migrator_analytics and the service connects as app_analytics, which owns nothing (the
  # changelog grants it what it may touch). The refresh job's first run is a day away, so no cached context refreshes
  # behind a test's back.
  # With tenancy, gradle/tenancy.gradle already puts src/test/resources (where the template's copy is) on the suite's
  # classpath: a second copy would be a duplicate resource.
  [ "$TENANCY" = 1 ] || put "$SKILL/platform/analytics/compose/init-analytics.sql" "$SVC/src/integrationTest/resources/analytics/init-analytics.sql"
  IBASE=$SVC/src/integrationTest/java/$ROOT_PATH/integration/AbstractIntegrationTest.java
  perl -0pi -e 's|(\.withPassword\("test"\))|$1\n            .withInitScript("analytics/init-analytics.sql")|;
                s|("management\.otlp\.metrics\.export\.enabled=false")|$1,\n    "elioo.analytics.refresh-interval=PT24H"|' "$IBASE"
  for needle in 'withInitScript("analytics/init-analytics.sql")' '"elioo.analytics.refresh-interval=PT24H"'; do
    grep -qF "$needle" "$IBASE" || fail "AbstractIntegrationTest has no line to patch for: $needle"
  done
  if [ "$STACK" = reactive ]; then
    perl -0pi -e 's|("spring\.r2dbc\.username", )POSTGRES::getUsername|$1() -> "app_analytics"|;
                  s|("spring\.r2dbc\.password", )POSTGRES::getPassword|$1() -> "app_analytics"|;
                  s|("spring\.liquibase\.user", )POSTGRES::getUsername|$1() -> "migrator_analytics"|;
                  s|("spring\.liquibase\.password", )POSTGRES::getPassword|$1() -> "migrator_analytics"|' "$IBASE"
    for needle in '"spring.r2dbc.username", () -> "app_analytics"' '"spring.r2dbc.password", () -> "app_analytics"' \
                  '"spring.liquibase.user", () -> "migrator_analytics"' '"spring.liquibase.password", () -> "migrator_analytics"'; do
      grep -qF "$needle" "$IBASE" || fail "AbstractIntegrationTest has no line to patch for: $needle"
    done
  else
    # One JDBC DataSource serves the service; Liquibase takes its own login from spring.liquibase.user/password. The
    # service's pool logs in as app_analytics and Liquibase as migrator_analytics, as a deploy does.
    perl -0pi -e 's|(registry\.add\("spring\.datasource\.username", )POSTGRES::getUsername|$1() -> "app_analytics"|;
                  s|(registry\.add\("spring\.datasource\.password", )POSTGRES::getPassword\);|$1() -> "app_analytics");\n        registry.add("spring.liquibase.user", () -> "migrator_analytics");\n        registry.add("spring.liquibase.password", () -> "migrator_analytics");|' "$IBASE"
    for needle in 'registry.add("spring.datasource.username", () -> "app_analytics")' 'registry.add("spring.datasource.password", () -> "app_analytics")' \
                  'registry.add("spring.liquibase.user", () -> "migrator_analytics")' 'registry.add("spring.liquibase.password", () -> "migrator_analytics")'; do
      grep -qF "$needle" "$IBASE" || fail "AbstractIntegrationTest has no line to patch for: $needle"
    done
  fi
  # Two kit tests create and drop probe tables in the service's schema, which the app login may not do.
  rm -rf "$SVC/src/integrationTest/java/$ROOT_PATH/integration/base" "$SVC/src/integrationTest/java/$ROOT_PATH/integration/idempotency" \
         "$SVC/src/integrationTest/java/$ROOT_PATH/integration/migrate"
  # With messaging, three tests use probe tables of the service's schema (the removed base package's repository, the
  # listener's view): the app login may not create them.
  rm -f "$SVC/src/integrationTest/java/$ROOT_PATH/integration/messaging/"{RepublishIntegrationTest,ListenerIntegrationTest,ListenerErrorsIntegrationTest}.java
  if [ "$TENANCY" = 1 ]; then
    # The tenancy layer's tests that bootstrap databases and logins of their own (TenancySql, MigrateRun) name the service's
    # logins app_<service> and migrator_<service>: here the very roles of the analytics database, whose passwords they
    # reset on the shared container. The layer's own renders (--tenancy, --tenancy-rls) run them; here AnalyticsMigrateDeploy-
    # IntegrationTest replaces the deploy test, and the tenancy checks that need no bootstrap (admission, routes, readiness)
    # stay. The search matches comment lines too, so a file that only mentions
    # one of these classes in a comment is removed as well.
    grep -rlE '\b(TenancySql|MigrateRun|AbstractTenancyIntegrationTest)\b' "$SVC/src/integrationTest/java" \
      | while IFS= read -r f; do rm -f "$f"; done
    # Identity-only tenancy sets spring.liquibase.enabled=false (tenancy.properties), so the schema is not made by
    # Liquibase at start-up but by TestTenancy.prepare, which applies the master changelog before any test. The kit's copy
    # connects as the container's superuser, which would own the schemas raw and report and leave migrator_analytics with
    # no USAGE on them: it connects as the migrator here, as a deploy does. (The harness patch of spring.liquibase.user
    # above only matters where Liquibase runs at start-up.)
    TT=$SVC/src/integrationTest/java/$ROOT_PATH/integration/TestTenancy.java
    perl -0pi -e 's|DriverManager\.getConnection\(postgres\.getJdbcUrl\(\), postgres\.getUsername\(\),\s*postgres\.getPassword\(\)\)|DriverManager.getConnection(postgres.getJdbcUrl(), "migrator_analytics",\n                "migrator_analytics")|' "$TT"
    grep -qF 'DriverManager.getConnection(postgres.getJdbcUrl(), "migrator_analytics",' "$TT" \
      || fail "TestTenancy.prepare has no superuser connection to patch to migrator_analytics"
    grep -q 'postgres\.getUsername()' "$TT" && fail "TestTenancy still connects as the container's superuser"
    # Plan 1's final outbox tests (they run under tenancy now) write and read the service's outbox table as the app login.
    # The analytics service publishes nothing (the relay is off, audit is off) and app_analytics has no grant on it, so
    # these four have nothing to prove here; the tenancy layer's own renders run them.
    rm -f "$SVC/src/integrationTest/java/$ROOT_PATH/integration/audit/AuditOutboxIntegrationTest.java" \
          "$SVC/src/integrationTest/java/$ROOT_PATH/integration/messaging/"{OutboxRelay,OutboxStore,OutboxWriter}IntegrationTest.java
  fi
  # Appended after the kit's includes, then analytics.properties joins the one spring.config.import line.
  for layer in common "$STACK"; do
    INC=$TPL/$layer/analytics/resources/db/changelog/analytics-include.yaml
    [ -f "$INC" ] && grep -v '^#' "$INC" >> "$MASTER"
  done
  APP_PROPS=$SVC/src/main/resources/application.properties
  join_config_import "$APP_PROPS" analytics.properties
  # With tenancy the analytics service is an identity-only tenancy service in the mode tenancy (R18): its Liquibase
  # context defaults to tenancy here, and the routes are split in analytics.properties itself.
  if [ "$TENANCY" = 1 ]; then
    perl -pi -e 's/^(spring\.liquibase\.contexts=\$\{ANALYTICS_MODE:)single\}$/${1}tenancy}/' "$SVC/src/main/resources/analytics.properties"
    grep -qx 'spring.liquibase.contexts=${ANALYTICS_MODE:tenancy}' "$SVC/src/main/resources/analytics.properties" \
      || fail "analytics.properties has no ANALYTICS_MODE default to set to tenancy"
  fi
  # The kit's integration base reads the service's roles from application.properties itself, not from an imported
  # file: both of the service's role segments are listed there too (analytics.properties says the same).
  perl -pi -e 's|^(elioo\.security\.roles=).*$|${1}analytics-viewer,analytics-admin|' "$APP_PROPS"
  grep -qx 'elioo.security.roles=analytics-viewer,analytics-admin' "$APP_PROPS" || fail "application.properties has no roles line to extend"
elif [ "$MODE" != kit-only ]; then
  no_overlap "$TPL"
  # Fed by process substitution, not a pipe: a pipe runs the loop in a subshell, where fail
  # prints but does not stop the script.
  while IFS= read -r lrel; do
    case ${lrel#*/} in
      messaging/*|audit/*|tenancy/*|analytics/*) continue ;;   # laid down below, with --messaging, --audit, --tenancy and --analytics-service
      *) place_template "$TPL/$lrel" "${lrel#*/}" "$lrel" ;;
    esac
  done < <(for layer in common "$STACK"; do files_in "$TPL/$layer" | sed "s|^|$layer/|"; done)

  # Messaging templates (templates/README.md "Messaging", GUIDE §16): the same destinations without
  # messaging/. A messaging template never replaces a plain one.
  if [ "$MESSAGING" = 1 ]; then
    TPL_NO_REPLACE=1
    while IFS= read -r lrel; do
      layer=${lrel%%/*}
      place_template "$TPL/$layer/messaging/${lrel#*/}" "${lrel#*/}" "$layer/messaging/${lrel#*/}"
    done < <(for layer in common "$STACK"; do
               [ -d "$TPL/$layer/messaging" ] && files_in "$TPL/$layer/messaging" | sed "s|^|$layer/|"
             done)
    TPL_NO_REPLACE=0
  fi

  # Audit templates (templates/README.md "Audit", GUIDE §17): the same destinations without audit/.
  # An audit template never replaces a plain or a messaging one.
  if [ "$AUDIT" = 1 ]; then
    TPL_NO_REPLACE=1
    while IFS= read -r lrel; do
      layer=${lrel%%/*}
      place_template "$TPL/$layer/audit/${lrel#*/}" "${lrel#*/}" "$layer/audit/${lrel#*/}"
    done < <(for layer in common "$STACK"; do
               [ -d "$TPL/$layer/audit" ] && files_in "$TPL/$layer/audit" | sed "s|^|$layer/|"
             done)
    TPL_NO_REPLACE=0
  fi

  # Tenancy templates (templates/README.md "Tenancy", GUIDE §18, P51): the same destinations without tenancy/, the ref
  # read example. A tenancy template never replaces a plain, messaging or audit one.
  if [ "$TENANCY" = 1 ] && [ "$ISOLATION" = schema ]; then
    TPL_NO_REPLACE=1
    while IFS= read -r lrel; do
      layer=${lrel%%/*}
      place_template "$TPL/$layer/tenancy/${lrel#*/}" "${lrel#*/}" "$layer/tenancy/${lrel#*/}"
    done < <(for layer in common "$STACK"; do
               [ -d "$TPL/$layer/tenancy" ] && files_in "$TPL/$layer/tenancy" | sed "s|^|$layer/|"
             done)
    TPL_NO_REPLACE=0
  fi

  # Fixtures: the owner slice and the remote client the templates expect to exist, and the slice's
  # feature-flag proof (a switch and an @Unreleased endpoint, GUIDE §15). One inbound style per
  # service: controller-only/ is left out in functional mode, functional-only/ in every other.
  FIX=$SAMPLE_SRC/fixtures/$STACK
  while IFS= read -r rel; do
    case $rel in
      functional-only/*) [ "$MODE" = functional ] || continue; put "$FIX/$rel" "$OUT/${rel#functional-only/}" ;;
      controller-only/*) [ "$MODE" = functional ] && continue; put "$FIX/$rel" "$OUT/${rel#controller-only/}" ;;
      master-include.yaml) : ;;
      *) put "$FIX/$rel" "$OUT/$rel" ;;
    esac
  done < <(cd "$FIX" && find . -type f | sed 's|^\./||')

  # Changelog: the kit's tables (the outbox among them, with --messaging) are already in the master;
  # then the owner's table (the slice's FK points at it), the slice's, and last the messaging
  # templates' (the view of the source the slice consumes). The tenancy layer removes the master
  # (its REMOVES): tests/sample/tenancy/apply.sh includes the same files in the tenant changelog.
  if [ -f "$MASTER" ]; then
    INCLUDE=resources/db/changelog/master-include.yaml
    grep -v '^#' "$FIX/master-include.yaml" >> "$MASTER"
    for layer in common "$STACK"; do
      [ -f "$TPL/$layer/$INCLUDE" ] && grep -v '^#' "$TPL/$layer/$INCLUDE" >> "$MASTER"
    done
    if [ "$MESSAGING" = 1 ]; then
      for layer in common "$STACK"; do
        [ -f "$TPL/$layer/messaging/resources/db/changelog/messaging-include.yaml" ] \
          && grep -v '^#' "$TPL/$layer/messaging/resources/db/changelog/messaging-include.yaml" >> "$MASTER"
      done
    fi
  elif [ "$TENANCY" = 0 ] || [ "$ISOLATION" = rls ]; then
    fail "no master changelog $MASTER"
  fi

  # The ref changelog (tenancy): the kit's file is empty ("databaseChangeLog: []"); the ref template's include goes in it.
  if [ "$TENANCY" = 1 ] && [ "$ISOLATION" = schema ]; then
    REF=$SVC/src/main/resources/db/changelog/ref/db.changelog-ref.yaml
    [ -f "$REF" ] || fail "no ref changelog $REF"
    grep -qx 'databaseChangeLog: \[\]' "$REF" || fail "$REF has no empty databaseChangeLog to append to"
    perl -pi -e 's/^databaseChangeLog: \[\]$/databaseChangeLog:/' "$REF"
    for layer in common "$STACK"; do
      [ -f "$TPL/$layer/tenancy/resources/db/changelog/ref/ref-include.yaml" ] \
        && grep -v '^#' "$TPL/$layer/tenancy/resources/db/changelog/ref/ref-include.yaml" >> "$REF"
    done
  fi

  # The error codes templates/README.md says to add to ErrorCode.
  EC=$SVC/src/main/java/$ROOT_PATH/core/validation/ErrorCode.java
  ANCHOR='// Domain codes go here, one block per slice'
  grep -qF "$ANCHOR" "$EC" || fail "ErrorCode.java has no anchor line '$ANCHOR'"
  CODES="$SAMPLE_SRC/error-codes.txt" ANCHOR="$ANCHOR" perl -0pi -e \
    'BEGIN { local $/; open(my $f, "<", $ENV{CODES}) or die "no $ENV{CODES}"; $c = <$f>; } s/(\Q$ENV{ANCHOR}\E\n)/$1$c/' "$EC" \
    || fail "could not insert error codes"
fi

if [ "$MODE" = violation ]; then
  [ -f "$V/EXPECT" ] || fail "no violation fixture tests/sample/violations/{$STACK,common}/$RULE/EXPECT"
  [ -d "$V/files" ] && cp -R "$V/files/." "$OUT/"
  [ -f "$V/apply.sh" ] && { (cd "$OUT" && bash "$V/apply.sh") >>"$LOG" 2>&1 || fail "violation $RULE: apply.sh failed"; }
fi

# --- placeholders in contents --------------------------------------------------------
VALUES="$VALUES_FILE" find "$OUT" -type f \( -name '*.java' -o -name '*.gradle' -o -name '*.toml' \
  -o -name '*.xml' -o -name '*.properties' -o -name '*.yaml' -o -name '*.yml' -o -name '*.sql' -o -name 'Dockerfile' \
  -o -name '*.http' -o -name '*.md' -o -name '*.sh' -o -name '*.json' -o -name '*.lock' -o -name '*.factories' \) -print0 | VALUES="$VALUES_FILE" xargs -0 perl -pi -e '
    BEGIN { open(my $f, "<", $ENV{VALUES}) or die; while (<$f>) { chomp; next if /^\s*(#|$)/; my ($k, $v) = split /=/, $_, 2; $m{$k} = $v; } }
    s/\{\{([A-Za-z_-]+)\}\}/exists $m{$1} ? $m{$1} : "{{$1}}"/ge'

PH='\{\{[A-Za-z][A-Za-z_-]*\}\}'
LEFT=$(grep -rlE "$PH" "$OUT" 2>/dev/null)
if [ -n "$LEFT" ]; then
  first=$(grep -rnE "$PH" "$OUT" | head -1)
  fail "unrendered placeholder in $first"
fi

# The published slice (templates/README.md "Messaging"): edits the rendered plain slice, so it runs
# after the placeholders are filled.
if [ "$MODE" != kit-only ] && [ "$MODE" != analytics-service ] && [ "$MESSAGING" = 1 ]; then
  (cd "$OUT" && bash "$SAMPLE_SRC/messaging/apply.sh") >>"$LOG" 2>&1 || {
    tail -n 3 "$LOG"
    fail "tests/sample/messaging/apply.sh failed"
  }
fi

# The audited slice (templates/README.md "Audit"): edits the published slice, so it runs after it.
if [ "$MODE" != kit-only ] && [ "$AUDIT" = 1 ]; then
  (cd "$OUT" && bash "$SAMPLE_SRC/audit/apply.sh") >>"$LOG" 2>&1 || {
    tail -n 3 "$LOG"
    fail "tests/sample/audit/apply.sh failed"
  }
fi

# The tenant slice (P51): edits the audited or published slice, so it runs after both. Not with rls: the slice
# keeps its tables in the master changelog and its plain transactions.
if [ "$MODE" != kit-only ] && [ "$TENANCY" = 1 ] && [ "$ISOLATION" = schema ]; then
  (cd "$OUT" && bash "$SAMPLE_SRC/tenancy/apply.sh") >>"$LOG" 2>&1 || {
    tail -n 3 "$LOG"
    fail "tests/sample/tenancy/apply.sh failed"
  }
fi

# --- the tests a green build may skip (AG-N-75) ----------------------------------------------
# After ./gradlew build, scripts/junit-results-guard.py reads services/*/build/test-results: each suite (test,
# integrationTest) must run a test, and a skipped test must be one this table expects of the render. A row:
#   <when>|<kind>|<test class after the root package>|<why>
#   when  the render's tenancy (none, schema, rls) and layers (messaging, audit, analytics); '+' all of, ',' any of
#   kind  all: may be skipped whole; some: some of its tests may be skipped, never all; run: must report, skip nothing
# The gates are the kit's own (TestTenancy#servesTenants and #placesTenants, read from the kit sources) and the two the
# sample adds (tests/sample/audit/apply.sh, the allowlist lock writer). A --violation run is not read (it must fail).
EXPECTED_SKIPS='
# Without tenancy: the tests about a tenant claim are @EnabledIf servesTenants on one method.
none|some|integration\.flags\.FeatureGateIntegrationTest|routeFlagOffForOneTenantOnly needs a tenant
none|some|integration\.audit\.AuditOutboxIntegrationTest|auditRowCarriesTenantUnderTenancy needs a tenant
# With tenancy (either isolation): the tests of a one-schema service are @DisabledIf servesTenants.
schema,rls|all|integration\.security\.TrustGatewayModeIntegrationTest|one schema only
schema,rls|all|integration\.migrate\.MigrateDeployIntegrationTest|one schema only
schema,rls|all|integration\.messaging\.MessagingTracingIntegrationTest|one schema only
schema,rls|all|integration\.messaging\.KafkaOutageIntegrationTest|one schema only
schema,rls|all|integration\.analytics\.MigrateAnalyticsIntegrationTest|one schema only
# Schema isolation places tenants: every placesTenants suite must run (the AG-N-75 failure: a render that lost the
# tenancy seam would skip them all and stay green); only the rls deploy test is @DisabledIf placesTenants.
schema|some|integration\.tenancy\.RlsIsolationIntegrationTest|rlsDeployAppliesTheMasterChangelog is rls only
schema|run|integration\.tenancy\.MigrateTenantsIntegrationTest|placesTenants
schema|run|integration\.tenancy\.MigrateWatchIntegrationTest|placesTenants
schema|run|integration\.tenancy\.PlatformRlsIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantExportIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantIdempotencyIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantMessagingIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantPoolsIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantTransactionIntegrationTest|placesTenants
schema|run|integration\.tenancy\.PlatformChangelogUpgradeIntegrationTest|placesTenants
schema|run|integration\.tenancy\.TenantDirectoryCatchUpIntegrationTest|one method placesTenants
schema|run|integration\.tenancy\.TenantAdmissionIntegrationTest|one method placesTenants
schema+analytics|run|integration\.tenancy\.MigrateAnalyticsTenancyIntegrationTest|placesTenants
schema+analytics|run|integration\.tenancy\.MigrateAnalyticsNewColumnTenancyIntegrationTest|placesTenants
# Identity-only tenancy (R20) keeps the base seam: the placesTenants suites are skipped on purpose.
rls|all|integration\.tenancy\.(MigrateTenants|MigrateWatch|PlatformRls|TenantExport|TenantIdempotency|TenantMessaging|TenantPools|TenantTransaction|PlatformChangelogUpgrade)IntegrationTest|placesTenants
rls|some|integration\.tenancy\.(TenantDirectoryCatchUp|TenantAdmission)IntegrationTest|one method placesTenants
# The audited sample disables the kit test of a service with messaging off (tests/sample/audit/apply.sh).
audit|all|integration\.messaging\.RepublishIntegrationTest\$MessagingOff|an audited service refuses messaging off (P46)
# The allowlist lock writer runs only on request (-Danalytics.lock.write=true).
analytics|some|core\.analytics\.AnalyticsAllowlistTest|writeLock is @EnabledIfSystemProperty
'
SKIP_TAGS=none
[ "$TENANCY" = 1 ] && SKIP_TAGS=$ISOLATION
[ "$MESSAGING" = 1 ] && SKIP_TAGS=$SKIP_TAGS,messaging
[ "$AUDIT" = 1 ] && SKIP_TAGS=$SKIP_TAGS,audit
[ "$ANALYTICS" = 1 ] && SKIP_TAGS=$SKIP_TAGS,analytics

# --- wrapper -----------------------------------------------------------------------------
if [ ! -x "$WRAPPER_CACHE/gradlew" ]; then
  G=$(ls -d "$HOME"/.gradle/wrapper/dists/gradle-9*/*/gradle-9*/bin/gradle 2>/dev/null | tail -1)
  [ -n "$G" ] || fail "no Gradle 9 distribution under ~/.gradle/wrapper/dists to generate the wrapper"
  rm -rf "$WRAPPER_CACHE"; mkdir -p "$WRAPPER_CACHE"
  echo "rootProject.name = 'wrapper'" > "$WRAPPER_CACHE/settings.gradle"
  (cd "$WRAPPER_CACHE" && "$G" wrapper --gradle-version "$GRADLE_VERSION" --no-daemon -q) >>"$LOG" 2>&1 \
    || fail "gradle wrapper generation failed"
fi
cp "$WRAPPER_CACHE/gradlew" "$WRAPPER_CACHE/gradlew.bat" "$OUT/"
mkdir -p "$OUT/gradle/wrapper"
cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.jar" "$OUT/gradle/wrapper/"
[ -f "$OUT/gradle/wrapper/gradle-wrapper.properties" ] || cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.properties" "$OUT/gradle/wrapper/"

# --- build ---------------------------------------------------------------------------------
cd "$OUT" || exit 2
case $MODE in
  violation)
    # A rule that fires only when the app starts (P20's RouteRoleCheck) needs the integration
    # tests: the fixture's TASKS then names the Gradle arguments instead of the default.
    TASKS="check -x integrationTest"
    [ -f "$V/TASKS" ] && TASKS=$(tr '\n' ' ' < "$V/TASKS")
    # shellcheck disable=SC2086 # TASKS is a list of Gradle arguments
    if ./gradlew $TASKS --continue --console=plain >>"$LOG" 2>&1; then
      fail "violation $RULE: build passed (the rule did not fire)"
    fi
    # EXPECT: line 1 the rule, the other lines what its failure must name (the violating class).
    # For a rule that is a test (ArchUnit), those lines must appear inside THAT test's <failure>:
    # every @ArchTest field is a <testcase> in the report, passing ones included, so finding the
    # rule's name anywhere proves nothing. Other rules (Checkstyle, the compiler) must print every
    # line in the build output. A startup check (the pool rule) fails the tests whose context it
    # refuses, and Gradle prints only the exception's class: there, one test's <failure> must name
    # every line.
    python3 - "$V/EXPECT" "$LOG" services/*/build/test-results <<'PYEOF' || fail "violation $RULE: the build failed, but not on this rule with this class (read the log)"
import glob, os, re, sys
expect = [l.strip() for l in open(sys.argv[1]) if l.strip()]
rule, names = expect[0], expect[1:]
log = open(sys.argv[2], errors="replace").read()
reports = [f for d in sys.argv[3:] for f in glob.glob(os.path.join(d, "**", "*.xml"), recursive=True)]
cases = []
for f in reports:
    text = open(f, errors="replace").read()
    for m in re.finditer(r'<testcase name="([^"]*)"[^>]*?(?:/>|>(.*?)</testcase>)', text, re.S):
        if m.group(1) == rule:
            cases.append(m.group(2) or "")
if cases:
    failures = [c for c in cases if "<failure" in c]
    ok = any(all(n.replace("<", "&lt;").replace(">", "&gt;") in c or n in c for n in names) for c in failures)
    print(("rule test failed naming " + ", ".join(names)) if ok else "rule test did not fail on " + ", ".join(names))
    sys.exit(0 if ok else 1)
ok = rule in log and all(n in log for n in names)
if not ok:
    failures = [m.group(1) for f in reports
                for m in re.finditer(r'<failure\b[^>]*>(.*?)</failure>', open(f, errors="replace").read(), re.S)]
    if any(all(n in c for n in [rule] + names) for c in failures):
        print("a test failure names " + ", ".join([rule] + names))
        sys.exit(0)
print("build output names the rule and the class" if ok else "build output does not name " + ", ".join([rule] + names))
sys.exit(0 if ok else 1)
PYEOF
    echo "ok   sample --violation $RULE${MSG_SUFFIX:++$MSG_SUFFIX}${TEN_SUFFIX:++$TEN_SUFFIX}${ANA_SUFFIX:++$ANA_SUFFIX} (failed with: $(tr '\n' ' ' < "$V/EXPECT"))"
    ;;
  up)
    [ -f "$SAMPLE_SRC/up.sh" ] || fail "--up not implemented"
    bash "$SAMPLE_SRC/up.sh" "$OUT" >>"$LOG" 2>&1 || fail "smoke test failed"
    echo "ok   sample --up"
    ;;
  *)
    ./gradlew build --console=plain >>"$LOG" 2>&1 || {
      grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
      fail "build failed ($MODE${MSG_SUFFIX:++$MSG_SUFFIX}${TEN_SUFFIX:++$TEN_SUFFIX}${ANA_SUFFIX:++$ANA_SUFFIX})"
    }
    # A green build whose Checkstyle checked nothing is green for the wrong reason (it happened:
    # an exclusion matched the build/ directory the sample lives in).
    checked=$(grep -ho '<file name=' services/*/build/reports/checkstyle/main.xml 2>/dev/null | wc -l | tr -d ' ')
    [ "${checked:-0}" -gt 0 ] || fail "Checkstyle checked no source file ($MODE${MSG_SUFFIX:++$MSG_SUFFIX}${TEN_SUFFIX:++$TEN_SUFFIX}${ANA_SUFFIX:++$ANA_SUFFIX})"
    # A green build whose suites ran nothing, or skipped what this render must run, is green for the wrong reason.
    counts=$(python3 -I "$REPO/scripts/junit-results-guard.py" --tags "$SKIP_TAGS" --rules "$EXPECTED_SKIPS" "$OUT" 2>&1) || {
      printf '%s\n' "$counts" | head -15
      fail "the test results do not match this render's expected skips ($MODE${MSG_SUFFIX:++$MSG_SUFFIX}${TEN_SUFFIX:++$TEN_SUFFIX}${ANA_SUFFIX:++$ANA_SUFFIX}; EXPECTED_SKIPS in build-sample.sh)"
    }
    grep -E 'tests completed|BUILD SUCCESSFUL' "$LOG" | tail -3
    echo "ok   sample $MODE${MSG_SUFFIX:++$MSG_SUFFIX}${TEN_SUFFIX:++$TEN_SUFFIX}${ANA_SUFFIX:++$ANA_SUFFIX} (Checkstyle checked $checked files, $counts)"
    ;;
esac
