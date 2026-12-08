# Violation (P52, A§5.1): a column that identifies a person is published in clear, with no reason and no hash.
set -e
R=services/meds/src/main/resources
perl -pi -e 's/deleted_at\]/deleted_at, created_by]/ if /^\s*columns:/' "$R/analytics/allowlist.yaml"
grep -q 'created_by' "$R/analytics/allowlist.yaml"
