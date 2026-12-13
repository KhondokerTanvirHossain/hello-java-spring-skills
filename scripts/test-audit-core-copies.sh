#!/usr/bin/env bash
# Proves check-skill.sh's platform_audit_core check (B5, AG-N-73): runs the real check-skill.sh in a throwaway copy of
# the kit and the audit service's sources, with one copy or kit file changed per case, and asserts the verdict.
# check-skill.sh selftest runs it.
#
# Usage: bash scripts/test-audit-core-copies.sh    exit 0 when every case holds; one "FAIL <case>: ..." line per miss.

set -u
cd "$(dirname "$0")/.." || exit 2
SRC=$PWD
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
FAILS=0
R=$TMP/repo
S=skills/elioo-java-style
A=$R/$S/platform/audit/src
K=$R/$S/kit

# A fresh mirror: check-skill.sh, the kit, and the audit service's src/ (what the check reads).
fresh() {
  rm -rf "$R"; mkdir -p "$R/scripts" "$R/$S/platform/audit"
  cp "$SRC/scripts/check-skill.sh" "$R/scripts/"
  cp -R "$SRC/$S/kit" "$R/$S/kit"
  cp -R "$SRC/$S/platform/audit/src" "$R/$S/platform/audit/src"
}
# expect <case> <exit code> <text the output must hold>
expect() {
  local out rc
  out=$(bash "$R/scripts/check-skill.sh" platform_audit_core 2>&1); rc=$?
  if [ "$rc" != "$2" ]; then echo "FAIL $1: exit $rc, wanted $2: $out"; FAILS=$((FAILS + 1)); return; fi
  if ! printf '%s\n' "$out" | grep -qF -- "$3"; then echo "FAIL $1: output lacks '$3': $out"; FAILS=$((FAILS + 1)); return; fi
  echo "ok   $1"
}

fresh
expect clean_passes 0 'ok   platform_audit_core'

fresh; printf '// an audit-only edit\n' >> "$A/main/java/com/elioo/audit/core/adapter/in/web/GlobalExceptionHandler.java"
expect edited_main_copy_fails 1 'FAIL platform: audit core/adapter/in/web/GlobalExceptionHandler.java (src/main) differs from kit/servlet/src/main/java/{{rootPath}}/core/adapter/in/web/GlobalExceptionHandler.java'

fresh; printf '// an audit-only edit\n' >> "$A/test/java/com/elioo/audit/core/messaging/MessagingPropertiesTest.java"
expect edited_messaging_layer_test_copy_fails 1 'audit core/messaging/MessagingPropertiesTest.java (src/test) differs from kit/common/messaging/src/test/java/{{rootPath}}/core/messaging/MessagingPropertiesTest.java'

fresh; rm "$A/main/java/com/elioo/audit/core/filters/UserIdBaggage.java"
expect missing_copy_fails 1 'audit core/filters/UserIdBaggage.java (src/main) is missing (a copy of kit/common/src/main/java/{{rootPath}}/core/filters/UserIdBaggage.java'

# A kit fix the audit has not taken: the copy is now stale.
fresh; printf '// a kit fix\n' >> "$K/common/src/main/java/{{rootPath}}/core/util/PiiMasker.java"
expect stale_copy_after_kit_fix_fails 1 'audit core/util/PiiMasker.java (src/main) differs from kit/common/src/main/java/{{rootPath}}/core/util/PiiMasker.java'

fresh; rm "$K/servlet/src/test/java/{{rootPath}}/core/filters/IWebFilterTest.java"
expect kit_file_gone_fails 1 'PLATFORM_AUDIT_CORE names kit/servlet/src/test/.../core/filters/IWebFilterTest.java, which the kit no longer has'

[ $FAILS -eq 0 ]
