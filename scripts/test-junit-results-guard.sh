#!/usr/bin/env bash
# Proves scripts/junit-results-guard.py (B4, AG-N-75) against hand-made Gradle JUnit XML, with the EXPECTED_SKIPS table
# build-sample.sh really uses: one render per case, the verdict asserted. check-skill.sh selftest runs it.
#
# Usage: bash scripts/test-junit-results-guard.sh    exit 0 when every case holds; one "FAIL <case>: ..." line per miss.

set -u
cd "$(dirname "$0")/.." || exit 2
GUARD=$PWD/scripts/junit-results-guard.py
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
FAILS=0
P=$TMP/render
ROOT=com.elioo.meds

# The table, as build-sample.sh holds it (between EXPECTED_SKIPS=' and the closing ').
RULES=$(awk "/^EXPECTED_SKIPS='\$/ {f=1; next} f && /^'\$/ {exit} f" scripts/build-sample.sh)
[ -n "$RULES" ] || { echo "FAIL table: no EXPECTED_SKIPS in scripts/build-sample.sh"; exit 1; }

fresh() { rm -rf "$P"; mkdir -p "$P"; }
# xml <suite> <class after the root> <run> <skipped>: one TEST-*.xml as Gradle writes it, n run and m skipped cases.
xml() {
  local d=$P/services/meds/build/test-results/$1 c=$ROOT.$2 i
  mkdir -p "$d"
  {
    echo '<?xml version="1.0" encoding="UTF-8"?>'
    echo "<testsuite name=\"$c\" tests=\"$(($3 + $4))\" skipped=\"$4\" failures=\"0\" errors=\"0\" time=\"0.1\">"
    for ((i = 0; i < $3; i++)); do echo "  <testcase name=\"ran$i()\" classname=\"$c\" time=\"0.01\"/>"; done
    for ((i = 0; i < $4; i++)); do echo "  <testcase name=\"skipped$i()\" classname=\"$c\" time=\"0.0\"><skipped/></testcase>"; done
    echo '</testsuite>'
  } > "$d/TEST-$c.xml"
}
# A render's baseline: a unit test and an integration test that skip nothing.
base() { fresh; xml test core.util.IdsTest 3 0; xml integrationTest integration.LiquibaseMigrationTest 2 0; }
SCHEMA_RUN="MigrateTenants MigrateWatch PlatformRls TenantExport TenantIdempotency TenantMessaging TenantPools TenantTransaction PlatformChangelogUpgrade TenantDirectoryCatchUp TenantAdmission"
schema_suites() { local c; for c in $SCHEMA_RUN; do xml integrationTest "integration.tenancy.${c}IntegrationTest" 2 0; done; }

# expect <case> <tags> <exit code> [<text the output must hold>]
expect() {
  local out rc
  out=$(python3 -I "$GUARD" --tags "$2" --rules "$RULES" "$P" 2>&1); rc=$?
  if [ "$rc" != "$3" ]; then echo "FAIL $1: exit $rc, wanted $3: $out"; FAILS=$((FAILS + 1)); return; fi
  if [ -n "${4:-}" ] && ! printf '%s\n' "$out" | grep -qF -- "$4"; then
    echo "FAIL $1: output lacks '$4': $out"; FAILS=$((FAILS + 1)); return
  fi
  echo "ok   $1"
}

base; xml integrationTest integration.flags.FeatureGateIntegrationTest 5 1
expect plain_expected_skip_passes none 0 'tests=11 skipped=1'

fresh
expect no_results_fails none 1 'the test suite ran no test'

base; rm -rf "$P/services/meds/build/test-results/integrationTest"
expect no_integration_tests_fails none 1 'the integrationTest suite ran no test'

base; xml integrationTest integration.LiquibaseMigrationTest 0 2
expect all_skipped_suite_fails none 1 'the integrationTest suite ran no test'

base; xml integrationTest integration.vitalsign.VitalSignIntegrationTest 3 1
expect unexpected_skip_fails none 1 'VitalSignIntegrationTest skipped 1 of 4 test(s), and no expectation'

base; xml integrationTest integration.flags.FeatureGateIntegrationTest 0 6
expect some_skipped_whole_fails none 1 'FeatureGateIntegrationTest skipped all 6 test(s); only some may be skipped'

base; xml integrationTest integration.security.TrustGatewayModeIntegrationTest 0 3
expect one_schema_test_skipped_without_tenancy_fails none 1 'TrustGatewayModeIntegrationTest skipped 3 of 3'

base; schema_suites; xml integrationTest integration.security.TrustGatewayModeIntegrationTest 0 3
xml integrationTest integration.tenancy.RlsIsolationIntegrationTest 4 1
expect schema_passes schema,messaging 0 'skipped=4'

# AG-N-75: the render lost the tenancy seam, so a placesTenants suite skipped whole, and the build was green.
base; schema_suites; xml integrationTest integration.tenancy.MigrateTenantsIntegrationTest 0 5
expect schema_skipped_tenancy_suite_fails schema,messaging 1 'MigrateTenantsIntegrationTest skipped 5 of 5 test(s); it must run here'

base; schema_suites; rm "$P/services/meds/build/test-results/integrationTest/TEST-$ROOT.integration.tenancy.TenantPoolsIntegrationTest.xml"
expect schema_missing_tenancy_suite_fails schema,messaging 1 'no test class matching integration\.tenancy\.TenantPoolsIntegrationTest reported'

base; schema_suites
expect schema_analytics_needs_its_suites schema,messaging,analytics 1 'MigrateAnalyticsTenancyIntegrationTest reported'

base; for c in MigrateTenants TenantPools; do xml integrationTest "integration.tenancy.${c}IntegrationTest" 0 3; done
xml integrationTest 'integration.tenancy.TenantMessagingIntegrationTest$WhenSuspended' 0 2
xml integrationTest integration.tenancy.TenantAdmissionIntegrationTest 4 1
xml integrationTest integration.tenancy.RlsIsolationIntegrationTest 5 0
xml integrationTest integration.migrate.MigrateDeployIntegrationTest 0 2
expect rls_passes rls,messaging 0 'tests=25 skipped=11'

base; xml integrationTest integration.tenancy.RlsIsolationIntegrationTest 0 5
expect rls_skipped_rls_suite_fails rls,messaging 1 'RlsIsolationIntegrationTest skipped 5 of 5'

base; xml integrationTest 'integration.messaging.RepublishIntegrationTest$MessagingOff' 0 2
expect audit_disabled_nested_passes none,messaging,audit 0
expect audit_nested_without_audit_fails none,messaging 1 'RepublishIntegrationTest$MessagingOff skipped 2 of 2'

base; xml test core.analytics.AnalyticsAllowlistTest 7 1
expect analytics_lock_writer_passes none,analytics 0

# Every row of the table parses, whatever the render (a broken row is a usage error, exit 2).
base
expect table_parses none 0  # every row is parsed and compiled, not only the active ones
RULES_SAVED=$RULES; RULES='none|maybe|integration\.X|bad kind'
expect bad_row_is_usage_error none 2 'rules line 1'
RULES='rls|all|integration\.(X|Y|why'
expect bad_regex_is_usage_error schema 2 'bad class regex'
RULES=$RULES_SAVED

[ $FAILS -eq 0 ]
