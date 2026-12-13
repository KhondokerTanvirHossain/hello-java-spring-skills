#!/usr/bin/env bash
# Proves scripts/changeset-guard.py fires (B1, AG-N-64): builds a throwaway git repository with an applied changelog
# on main, makes one change per case on a branch, and asserts the guard's verdict. check-skill.sh selftest runs it.
#
# Usage: bash scripts/test-changeset-guard.sh    exit 0 when every case holds; one "FAIL <case>: ..." line per miss.

set -u
GUARD="$(cd "$(dirname "$0")" && pwd)/changeset-guard.py"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
FAILS=0
R=$TMP/repo
CL=svc/src/main/resources/db/changelog

g() { git -C "$R" -c user.name=test -c user.email=test@example.invalid -c commit.gpgsign=false -c core.hooksPath=/dev/null "$@"; }

# A fresh repository: main holds one applied changelog of two changesets and a test changelog; the case runs on a branch.
fresh() {
  rm -rf "$R"; mkdir -p "$R/$CL" "$R/svc/src/integrationTest/resources/db/changelog"
  g init -q -b main
  cat > "$R/$CL/create-thing-table.sql" <<'SQL'
--liquibase formatted sql

--changeset elioo:2026-01-01-create-thing-table
--comment: Thing table.
CREATE TABLE app.thing (id uuid NOT NULL);
--rollback DROP TABLE app.thing;

--changeset elioo:2026-01-02-index-thing
CREATE INDEX thing_id_idx ON app.thing (id);
--rollback DROP INDEX app.thing_id_idx;
SQL
  printf -- '--liquibase formatted sql\n\n--changeset elioo:t-1\nCREATE TABLE t (id int);\n' \
    > "$R/svc/src/integrationTest/resources/db/changelog/test.sql"
  printf 'databaseChangeLog:\n  - include:\n      file: db/changelog/create-thing-table.sql\n' > "$R/$CL/db.changelog-master.yaml"
  g add -A && g commit -qm base
  g checkout -qb feature
}

# expect <case> <exit code> [<text the output must hold>]: runs the guard on svc/ and checks the verdict.
expect() {
  local out rc
  # The caller's CHANGELOG_BASE_REF names a ref of the real repository, not of this one.
  out=$(cd "$R" && env -u CHANGELOG_BASE_REF python3 -I "$GUARD" svc 2>&1); rc=$?
  if [ "$rc" != "$2" ]; then echo "FAIL $1: exit $rc, wanted $2: $out"; FAILS=$((FAILS + 1)); return; fi
  if [ -n "${3:-}" ] && ! printf '%s\n' "$out" | grep -qF -- "$3"; then
    echo "FAIL $1: output lacks '$3': $out"; FAILS=$((FAILS + 1)); return
  fi
  echo "ok   $1"
}
F=$R/$CL/create-thing-table.sql
edit() { python3 -I -c 'import sys; p, a, b = sys.argv[1:]; s = open(p).read(); assert a in s, a; open(p, "w").write(s.replace(a, b, 1))' "$F" "$1" "$2"; }

fresh
expect unchanged 0

fresh; edit 'NOT NULL);' 'NOT NULL, name text);'
expect edited_body_fails 1 'create-thing-table.sql: changeset elioo:2026-01-01-create-thing-table was applied and its text changed'

fresh; edit 'Thing table.' 'Thing table, reworded.'
expect edited_comment_fails 1 'elioo:2026-01-01-create-thing-table'

fresh; g commit -qam noop --allow-empty; edit 'NOT NULL);' 'NOT NULL, name text);'; g commit -qam edit
expect committed_edit_fails 1 'elioo:2026-01-01-create-thing-table'

fresh; edit $'--comment: Thing table.\nCREATE TABLE app.thing (id uuid NOT NULL);' \
  $'--validCheckSum: ANY\n--comment: Thing table.\nCREATE TABLE app.thing (id uuid NOT NULL, name text);'
expect valid_checksum_passes 0

fresh; edit 'CREATE TABLE app.thing (id uuid NOT NULL);' $'CREATE  TABLE app.thing (\n    id   uuid NOT NULL\n);   \n\n'
expect whitespace_only_passes 0

fresh; edit $'\n--changeset elioo:2026-01-02-index-thing\nCREATE INDEX thing_id_idx ON app.thing (id);\n--rollback DROP INDEX app.thing_id_idx;\n' ''
expect deleted_changeset_fails 1 'changeset elioo:2026-01-02-index-thing was applied and is gone'

fresh; rm "$F"
expect deleted_file_fails 1 'create-thing-table.sql: an applied changelog was deleted or moved'

fresh; g mv "$CL/create-thing-table.sql" "$CL/thing.sql"
expect moved_file_fails 1 'create-thing-table.sql: an applied changelog was deleted or moved'

fresh; printf '\n--changeset elioo:2026-02-01-add-name\nALTER TABLE app.thing ADD COLUMN name text;\n--rollback ALTER TABLE app.thing DROP COLUMN name;\n' >> "$F"
printf -- '--liquibase formatted sql\n\n--changeset elioo:2026-02-02-new\nCREATE TABLE app.other (id uuid);\n' > "$R/$CL/create-other-table.sql"
expect new_changeset_and_file_pass 0

fresh; printf 'CREATE TABLE u (id int);\n' >> "$R/svc/src/integrationTest/resources/db/changelog/test.sql"
expect test_changelog_not_guarded 0

fresh; printf -- '  - changeSet:\n      id: x\n      author: y\n' >> "$R/$CL/db.changelog-master.yaml"
expect yaml_changeset_fails 1 'db.changelog-master.yaml: declares a changeSet'

# A branch behind main: main later edits a changeset with --validCheckSum; the branch holds the older text and is not blamed.
fresh; g checkout -q main
edit 'NOT NULL);' $'NOT NULL, name text);'; edit '--comment: Thing table.' $'--validCheckSum: ANY\n--comment: Thing table.'
g commit -qam 'main edit'; g checkout -q feature
expect branch_behind_base_passes 0

# No base ref: the guard prints a note and compares nothing (exit 3).
fresh; g branch -q -m main trunk
out=$(cd "$R" && env -u CHANGELOG_BASE_REF python3 -I "$GUARD" svc 2>&1); rc=$?
if [ "$rc" = 3 ] && printf '%s\n' "$out" | grep -q '^note: no base ref'; then echo "ok   no_base_ref_notes"
else echo "FAIL no_base_ref_notes: exit $rc: $out"; FAILS=$((FAILS + 1)); fi

# A runOnChange:true changeset may change (Liquibase runs it again); one that only gains the attribute may not.
fresh; g checkout -q main
printf -- '--liquibase formatted sql\n\n--changeset elioo:2026-01-03-grant runAlways:true runOnChange:true\nGRANT SELECT ON app.thing TO app;\n' \
  > "$R/$CL/grant.sql"; g add -A; g commit -qm grant; g checkout -q feature; g merge -q --ff-only main
python3 -I -c 'import sys; p = sys.argv[1]; s = open(p).read(); open(p, "w").write(s.replace("GRANT SELECT", "GRANT SELECT, INSERT"))' "$R/$CL/grant.sql"
expect run_on_change_edit_passes 0
fresh; edit '--changeset elioo:2026-01-01-create-thing-table' '--changeset elioo:2026-01-01-create-thing-table runOnChange:true'
edit 'NOT NULL);' 'NOT NULL, name text);'
expect run_on_change_added_with_edit_fails 1 'elioo:2026-01-01-create-thing-table was applied and its text changed'

# An explicit base ref that names no commit fails; only the default ref may be missing.
fresh
out=$(cd "$R" && CHANGELOG_BASE_REF=no-such-ref python3 -I "$GUARD" svc 2>&1); rc=$?
if [ "$rc" = 1 ] && printf '%s\n' "$out" | grep -qF 'the base ref no-such-ref'; then echo "ok   explicit_bad_base_ref_fails"
else echo "FAIL explicit_bad_base_ref_fails: exit $rc: $out"; FAILS=$((FAILS + 1)); fi

# CHANGELOG_BASE_REF overrides the default.
fresh; g branch -q base-here; edit 'NOT NULL);' 'NOT NULL, name text);'; g commit -qam edit; g branch -q -f base-here HEAD
out=$(cd "$R" && CHANGELOG_BASE_REF=base-here python3 -I "$GUARD" svc 2>&1); rc=$?
if [ "$rc" = 0 ]; then echo "ok   base_ref_env_override"; else echo "FAIL base_ref_env_override: exit $rc: $out"; FAILS=$((FAILS + 1)); fi

[ $FAILS -eq 0 ]
