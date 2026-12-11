# Violation (P52, R9): a published column is renamed in the changelog and in the allowlist, and the
# allowlist stays at version 1, which the lock says published `type`.
set -e
R=services/meds/src/main/resources
cat > "$R/db/changelog/rename-vital-sign-type.sql" <<'SQL'
--liquibase formatted sql

--changeset elioo:{{date}}-rename-vital-sign-type
--comment: Violation fixture: a column the allowlist published is renamed.
ALTER TABLE {{schema}}.{{table}} RENAME COLUMN type TO kind;

--rollback ALTER TABLE {{schema}}.{{table}} RENAME COLUMN kind TO type;
SQL
printf '  - include:\n      file: db/changelog/rename-vital-sign-type.sql\n' >> "$R/db/changelog/db.changelog-master.yaml"
perl -pi -e 's/\btype\b/kind/ if /^\s*columns:/' "$R/analytics/allowlist.yaml"
grep -q 'kind' "$R/analytics/allowlist.yaml"
grep -q '^version: 1$' "$R/analytics/allowlist.yaml"
