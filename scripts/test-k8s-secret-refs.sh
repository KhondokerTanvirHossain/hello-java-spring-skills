#!/usr/bin/env bash
# Proves scripts/k8s-secret-refs.py (B6, AG-N-74 a) on small manifests, one per case, each holding one way a secret
# could hide in the clear; and that a clean one passes. check-skill.sh selftest runs it. Needs python3 with PyYAML.
#
# Usage: bash scripts/test-k8s-secret-refs.sh    exit 0 when every case holds; one "FAIL <case>: ..." line per miss.

set -u
GUARD="$(cd "$(dirname "$0")" && pwd)/k8s-secret-refs.py"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
FAILS=0
D=$TMP/k8s

# A Deployment whose one container has the env entries given on stdin (indented as list items under env:).
deployment() {
  cat <<'YAML'
apiVersion: apps/v1
kind: Deployment
metadata:
  name: svc
spec:
  template:
    spec:
      containers:
        - name: svc
          image: svc:1
          env:
YAML
  sed 's/^/            /'
}
# expect <case> <exit code> [<text the output must hold>]: runs the guard on $D, then empties it.
expect() {
  local out rc
  out=$(python3 -I "$GUARD" "$D" 2>&1); rc=$?
  rm -rf "$D"; mkdir -p "$D"
  if [ "$rc" != "$2" ]; then echo "FAIL $1: exit $rc, wanted $2: $out"; FAILS=$((FAILS + 1)); return; fi
  if [ -n "${3:-}" ] && ! printf '%s\n' "$out" | grep -qF -- "$3"; then
    echo "FAIL $1: output lacks '$3': $out"; FAILS=$((FAILS + 1)); return
  fi
  echo "ok   $1"
}
mkdir -p "$D"

deployment > "$D/deployment.yaml" <<'YAML'
- name: DB_PASSWORD
  valueFrom:
    secretKeyRef: {name: db, key: password}
- name: KEYCLOAK_URL
  value: http://keycloak:8080
- name: PASSTHROUGH_HEADERS
  value: x-request-id
YAML
expect clean_passes 0

deployment > "$D/deployment.yaml" <<'YAML'
- name: DB_PASSWORD
  valueFrom:
    configMapKeyRef: {name: db, key: password}
YAML
expect config_map_key_ref_fails 1 'env DB_PASSWORD takes valueFrom.configMapKeyRef'

deployment > "$D/deployment.yaml" <<'YAML'
- {name: CACHE_PASSWORD, value: hunter2}
YAML
expect flow_style_literal_fails 1 'env CACHE_PASSWORD has a literal value'

deployment > "$D/deployment.yaml" <<'YAML'
- name: "DB_PASSWORD"
  value: "hunter2"
YAML
expect quoted_name_fails 1 'env DB_PASSWORD has a literal value'

deployment > "$D/deployment.yaml" <<'YAML'
- name: S3_SECRET_KEY
  valueFrom:
    fieldRef: {fieldPath: metadata.name}
YAML
expect digit_name_field_ref_fails 1 'env S3_SECRET_KEY takes valueFrom.fieldRef'

deployment > "$D/deployment.yaml" <<'YAML'
- name: OAUTH2_CLIENT_SECRET
  value: abc
- name: API_CREDENTIALS
  value: abc
YAML
expect other_secret_names_fail 1 'env API_CREDENTIALS has a literal value'

{ deployment <<'YAML'
- name: LOG_LEVEL
  value: info
YAML
  printf '          envFrom:\n            - configMapRef: {name: svc-env}\n'; } > "$D/deployment.yaml"
cat > "$D/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: svc-env
data:
  REDIS_HOST: redis
  REDIS_PASSWORD: hunter2
YAML
expect env_from_config_map_literal_fails 1 'ConfigMap/svc-env: data.REDIS_PASSWORD holds a literal'

{ deployment <<'YAML'
- name: LOG_LEVEL
  value: info
YAML
  printf '          envFrom:\n            - configMapRef: {name: elsewhere}\n'; } > "$D/deployment.yaml"
expect env_from_missing_config_map_fails 1 'envFrom configMapRef elsewhere is not a ConfigMap of'

cat > "$D/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: svc-config
data:
  application.yaml: |
    db:
      username: app
      password: ${DB_PASSWORD}
      optional-token: ${FLAGS_TOKEN:}
  overlay.env: |
    # no secret here
    CLIENT_ID=svc
YAML
expect config_body_placeholders_pass 0

cat > "$D/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: svc-config
data:
  application.yaml: |
    keycloak:
      admin-password: hunter2
YAML
expect config_body_yaml_literal_fails 1 'data.application.yaml: keycloak.admin-password holds a literal'

cat > "$D/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: svc-config
data:
  application.yaml: |
    db:
      password: ${DB_PASSWORD:hunter2}
YAML
expect placeholder_default_literal_fails 1 'db.password holds a literal'

cat > "$D/configmap.yaml" <<'YAML'
apiVersion: v1
kind: ConfigMap
metadata:
  name: svc-config
data:
  overlay.env: |
    CLIENT_ID=svc
    CLIENT_SECRET=hunter2
YAML
expect config_body_env_literal_fails 1 'data.overlay.env line 2: CLIENT_SECRET holds a literal'

cat > "$D/connector.yaml" <<'YAML'
apiVersion: kafka.strimzi.io/v1
kind: KafkaConnector
metadata:
  name: analytics-source-svc
spec:
  class: io.debezium.connector.postgresql.PostgresConnector
  config:
    database.user: cdc_svc
    database.password: hunter2
    transforms.hash.hmac.key: ${secrets:kafka/analytics-hmac:key}
YAML
expect connector_literal_password_fails 1 'KafkaConnector/analytics-source-svc: config database.password is not a ${secrets:...}'

cat > "$D/connector.yaml" <<'YAML'
apiVersion: kafka.strimzi.io/v1
kind: KafkaConnector
metadata:
  name: analytics-source-svc
spec:
  config:
    database.password: ${secrets:kafka/cdc:password}
    transforms.hash.hmac.key: not-a-reference
    signal.consumer.sasl.jaas.config: ${secrets:kafka/kafka-connect:sasl.jaas.config}
YAML
expect connector_literal_hmac_key_fails 1 'config transforms.hash.hmac.key is not a'

cat > "$D/connector.json" <<'JSON'
{"name": "analytics-sink-svc", "config": {"connector.class": "io.debezium.connector.jdbc.JdbcSinkConnector",
 "connection.password": "hunter2"}}
JSON
expect connect_body_literal_password_fails 1 'config connection.password is not a'

cat > "$D/cluster.yaml" <<'YAML'
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata:
  name: analytics
spec:
  bootstrap:
    initdb: {database: analytics, owner: migrator_analytics}
  managed:
    roles:
      - {name: raw_owner, login: false}
      - {name: sink_analytics, login: true}
YAML
expect cnpg_without_secrets_fails 1 'managed role sink_analytics logs in without passwordSecret.name'

cat > "$D/cluster.yaml" <<'YAML'
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata:
  name: analytics
spec:
  bootstrap:
    initdb: {database: analytics, owner: migrator_analytics}
YAML
expect cnpg_initdb_without_secret_fails 1 'bootstrap.initdb owner migrator_analytics has no secret.name'

# Without PyYAML (-S hides every installed package) the guard says so and exits 2: it never passes unread.
deployment > "$D/deployment.yaml" <<'YAML'
- {name: DB_PASSWORD, value: x}
YAML
out=$(python3 -I -S "$GUARD" "$D" 2>&1); rc=$?
rm -rf "$D"; mkdir -p "$D"
if [ "$rc" = 2 ] && printf '%s\n' "$out" | grep -q '^PyYAML is not installed'; then echo "ok   no_pyyaml_fails_clearly"
else echo "FAIL no_pyyaml_fails_clearly: exit $rc: $out"; FAILS=$((FAILS + 1)); fi

[ $FAILS -eq 0 ]
