#!/usr/bin/env bash
# The analytics pipeline proof (P52): a source Postgres 17 with logical replication, Debezium and the platform's SMTs in
# Kafka Connect, Kafka, the Debezium JDBC sink and the analytics Postgres, all in one compose project. Each check prints
# "ok <name> (<seconds since start>s)"; a failed one prints "FAIL <name>: <reason>" on stderr.
# Usage: bash pipeline.sh [--tenancy]
#   no flag     one schema, "appointment": 12 checks.
#   --tenancy   two tenant schemas (t_acme, t_north_east) in one source database, the TenantId transform and the
#               tenancy changeset (row-level security) on the analytics side: 14 checks.
# Needs docker (compose v2), curl, jq, and python3 with PyYAML (render-connector.sh). The image elioo-kafka-connect:local
# (scripts/build-connect-image.sh; CONNECT_IMAGE overrides) must exist. Host ports (all on 127.0.0.1, all overridable):
# PIPELINE_CONNECT_PORT 18083, PIPELINE_KAFKA_PORT 19094, PIPELINE_ANALYTICS_PORT 15437. Everything else runs through
# "docker compose exec". Refuses to start under 5 GB free disk. The stack and its volumes are removed on exit; the
# images are left alone. PIPELINE_KEEP=1 keeps the stack up after the run, for debugging (remove it with
# "docker compose -p elioo-analytics-pipeline down -v").
set -u -o pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ANALYTICS=$(cd "$HERE/.." && pwd)
PLATFORM=$(cd "$ANALYTICS/.." && pwd)
TEMPLATES=$(cd "$PLATFORM/../templates/common/analytics" 2>/dev/null && pwd)
PROJECT=elioo-analytics-pipeline
COMPOSE_FILE=$HERE/pipeline-compose.yml

TENANCY=0
case "${1:-}" in
  "") ;;
  --tenancy) TENANCY=1 ;;
  *) echo "usage: $0 [--tenancy]" >&2; exit 2 ;;
esac

die() { echo "FAIL pipeline: $*" >&2; exit 1; }

# --- preflight ---------------------------------------------------------------------------------------------------------
command -v docker >/dev/null 2>&1 || die "docker is not installed"
command -v curl >/dev/null 2>&1 && command -v jq >/dev/null 2>&1 || die "needs curl and jq"
if ! command -v python3 >/dev/null 2>&1 || ! python3 -I -c 'import yaml' >/dev/null 2>&1; then
  die "needs python3 with PyYAML (render-connector.sh); try: python3 -m venv <dir> && <dir>/bin/pip install pyyaml, then put <dir>/bin on PATH"
fi
[ -f "$COMPOSE_FILE" ] || die "$COMPOSE_FILE is missing: there is no stack to start"
[ -f "$ANALYTICS/compose.yml" ] || die "$ANALYTICS/compose.yml is missing: there is no analytics database to start"
[ -d "$TEMPLATES" ] || die "templates/common/analytics is missing: no raw DDL to apply"
free_kb=$(df -Pk "$HERE" | awk 'NR==2{print $4}')
[ "${free_kb:-0}" -ge 5242880 ] || die "under 5 GB free disk ($((free_kb / 1024)) MB): not starting a stack"
IMAGE=${CONNECT_IMAGE:-elioo-kafka-connect:local}
docker image inspect "$IMAGE" >/dev/null 2>&1 || die "image $IMAGE is missing: run scripts/build-connect-image.sh"

CONNECT_PORT=${PIPELINE_CONNECT_PORT:-18083}
export CONNECT_PORT KAFKA_PORT=${PIPELINE_KAFKA_PORT:-19094} ANALYTICS_POSTGRES_PORT=${PIPELINE_ANALYTICS_PORT:-15437}
export COMPOSE_PROJECT_NAME=$PROJECT CONNECT_IMAGE=$IMAGE
CONNECT_URL=http://127.0.0.1:$CONNECT_PORT
export CONNECT_URL

WORK=$(mktemp -d)
export CONNECT_SECRETS_DIR=$WORK/secrets
mkdir -p "$WORK/secrets" "$WORK/ddl"
cp "$ANALYTICS/compose/secrets/system.properties" "$ANALYTICS/compose/secrets/sink.properties" "$WORK/secrets/"
CDC_PASSWORD=cdc_appointment_local
printf 'cdc.password=%s\n' "$CDC_PASSWORD" > "$WORK/secrets/appointment.properties"
HMAC_KEY=$(grep '^hmac.key=' "$WORK/secrets/system.properties" | cut -d= -f2-)

compose() { docker compose -p "$PROJECT" -f "$COMPOSE_FILE" "$@"; }
FAILS=0
OKS=0
T0=$SECONDS
cleanup() {
  local rc=$?
  if [ $FAILS -gt 0 ] || [ $rc -ne 0 ]; then
    echo "--- last lines of kafka-connect ---" >&2
    compose logs --no-color --tail 60 kafka-connect 2>&1 | cut -c1-400 >&2 || true
  fi
  if [ "${PIPELINE_KEEP:-0}" = 1 ]; then
    echo "PIPELINE_KEEP=1: the stack stays up (project $PROJECT; connect $CONNECT_URL); work files in $WORK" >&2
    return
  fi
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

pass() { OKS=$((OKS + 1)); printf 'ok %s (%ss)\n' "$1" "$((SECONDS - T0))"; }
bad() { FAILS=$((FAILS + 1)); printf 'FAIL %s: %s\n' "$1" "$2" >&2; }
# until_true <seconds> <command...>: polls every 2 s until the command succeeds.
until_true() {
  local end=$((SECONDS + $1)); shift
  until "$@" >/dev/null 2>&1; do
    [ $SECONDS -lt $end ] || return 1
    sleep 2
  done
}

# --- the databases -----------------------------------------------------------------------------------------------------
# src: the source database as its owner (a superuser, so it also reads what the CDC login may not). an: the analytics database.
src() { compose exec -T postgres psql -U elioo -d appointment -v ON_ERROR_STOP=1 -qAt "$@"; }
an() { compose exec -T analytics-postgres psql -U elioo -d analytics -v ON_ERROR_STOP=1 -qAt "$@"; }
migrate() { compose exec -T analytics-postgres psql -U migrator_analytics -d analytics -v ON_ERROR_STOP=1 -q; }
src_q() { src -c "$1"; }
an_q() { an -c "$1"; }
an_true() { [ "$(an_q "$1" 2>/dev/null)" = t ]; }

if [ $TENANCY -eq 1 ]; then
  SCHEMAS=(t_acme t_north_east)
  PRIMARY=t_acme
  TEN_FLAG=--tenancy
  TENANT_OF_PRIMARY=acme
else
  SCHEMAS=(appointment)
  PRIMARY=appointment
  TEN_FLAG=""
  TENANT_OF_PRIMARY=""
fi

DOCTOR_1=11111111-1111-4111-8111-111111111111
DOCTOR_2=22222222-2222-4222-8222-222222222222
PATIENT_1=aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa
PATIENT_2=bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb
SECRET_REASON=migraine-secret-reason

APPOINTMENT_COLUMNS='"id", "doctor_id", "patient_id", "starts_at", "status", "created_at", "updated_at", "deleted_at"'
DOCTOR_COLUMNS='"id", "specialty", "created_at", "updated_at", "deleted_at"'

# Equivalent to CdcPublication (the Java step is proven in the kit's integration test): the login, the heartbeat row, the column
# grants and the publication. $1 = 1 when the doctor table is published, $2 = 1 when appointment.room is.
publication_sql() {
  local with_doctor=$1 with_room=$2 schema columns="$APPOINTMENT_COLUMNS" tables='platform.cdc_heartbeat ("id", "beat_at")'
  [ "$with_room" = 1 ] && columns="$columns, \"room\""
  echo "GRANT USAGE ON SCHEMA platform TO cdc_appointment;"
  for schema in "${SCHEMAS[@]}"; do
    echo "GRANT USAGE ON SCHEMA $schema TO cdc_appointment;"
    echo "REVOKE ALL ON TABLE $schema.appointment FROM cdc_appointment;"
    echo "GRANT SELECT ($columns) ON TABLE $schema.appointment TO cdc_appointment;"
    tables="$tables, $schema.appointment ($columns)"
    if [ "$with_doctor" = 1 ]; then
      echo "REVOKE ALL ON TABLE $schema.doctor FROM cdc_appointment;"
      echo "GRANT SELECT ($DOCTOR_COLUMNS) ON TABLE $schema.doctor TO cdc_appointment;"
      tables="$tables, $schema.doctor ($DOCTOR_COLUMNS)"
    fi
  done
  echo "ALTER PUBLICATION analytics_appointment SET TABLE $tables;"
}

create_source() {
  local schema
  src_q "CREATE ROLE cdc_appointment LOGIN REPLICATION PASSWORD '$CDC_PASSWORD'" || return 1
  src <<SQL || return 1
CREATE SCHEMA platform;
CREATE TABLE platform.cdc_heartbeat (id varchar(32) PRIMARY KEY, beat_at timestamptz NOT NULL, tenant_id varchar(32));
INSERT INTO platform.cdc_heartbeat (id, beat_at) VALUES ('main', now());
GRANT USAGE ON SCHEMA platform TO cdc_appointment;
GRANT SELECT, UPDATE ON platform.cdc_heartbeat TO cdc_appointment;
SQL
  if [ $TENANCY -eq 1 ]; then
    src <<SQL || return 1
ALTER TABLE platform.cdc_heartbeat ENABLE ROW LEVEL SECURITY;
CREATE POLICY cdc_heartbeat_tenant ON platform.cdc_heartbeat USING (current_setting('app.tenant', true) IN (tenant_id, '*'));
CREATE POLICY cdc_heartbeat_appointment ON platform.cdc_heartbeat TO cdc_appointment USING (true) WITH CHECK (true);
SQL
  fi
  for schema in "${SCHEMAS[@]}"; do
    src <<SQL || return 1
CREATE SCHEMA $schema;
CREATE TABLE $schema.doctor (
  id uuid PRIMARY KEY, specialty varchar(64), created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(), deleted_at timestamptz);
CREATE TABLE $schema.appointment (
  id uuid PRIMARY KEY, doctor_id uuid NOT NULL, patient_id uuid NOT NULL, starts_at timestamptz NOT NULL,
  status varchar(32) NOT NULL, reason text, created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(), deleted_at timestamptz);
INSERT INTO $schema.doctor (id, specialty) VALUES ('$DOCTOR_1', 'cardiology'), ('$DOCTOR_2', 'neurology');
INSERT INTO $schema.appointment (id, doctor_id, patient_id, starts_at, status, reason) VALUES
  (gen_random_uuid(), '$DOCTOR_1', '$PATIENT_1', '2026-12-10 09:00:00+00', 'BOOKED', '$SECRET_REASON'),
  (gen_random_uuid(), '$DOCTOR_2', '$PATIENT_2', '2026-12-10 10:00:00+00', 'BOOKED', '$SECRET_REASON');
SQL
  done
  # The publication starts with the appointment table and the heartbeat; the doctor table joins in the signal check.
  src_q "CREATE PUBLICATION analytics_appointment FOR TABLE platform.cdc_heartbeat (id, beat_at)" || return 1
  publication_sql 0 0 | src || return 1
}

# The raw DDL of Task 8's template, rendered with the demo values and applied as the migrator, in the include order. The
# tenancy file runs only with --tenancy. A Liquibase formatted-SQL comment is a plain SQL comment to psql.
apply_raw_ddl() {
  local include=$TEMPLATES/resources/db/changelog/analytics-include.yaml file name
  while IFS= read -r file; do
    name=${file##*/}
    case $name in
      enable-row-level-security.sql) [ $TENANCY -eq 1 ] || continue ;;
      grant-app-on-kit-tables.sql) continue ;; # grants on the kit's idempotency table, which this stack does not have
    esac
    name=${name//\{\{source_context\}\}/appointment}
    sed -e 's/{{source_context}}/appointment/g' -e 's/{{source_service}}/appointment/g' -e 's/{{date}}/2026-12-09/g' \
      "$TEMPLATES/resources/$file" > "$WORK/ddl/$name" || return 1
    migrate < "$WORK/ddl/$name" || { echo "raw DDL $name failed" >&2; return 1; }
  done < <(sed -n 's/^ *file: *//p' "$include")
}

create_topic() { # name partitions [config...]
  local name=$1 partitions=$2 args=() c; shift 2
  for c in "$@"; do args+=(--config "$c"); done
  compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists \
    --topic "$name" --partitions "$partitions" --replication-factor 1 ${args[@]+"${args[@]}"} >/dev/null
}
create_cdc_topics() {
  local t
  for t in cdc.appointment.appointment cdc.appointment.doctor cdc.appointment.cdc_heartbeat; do
    create_topic "$t" 6 cleanup.policy=delete retention.ms=604800000 || return 1
  done
  create_topic cdc.signal.appointment 1 cleanup.policy=delete retention.ms=604800000 || return 1
  create_topic cdc.heartbeat.appointment 1 cleanup.policy=delete retention.ms=86400000 || return 1
}

# Writes an allowlist: $1 file, $2 version, $3 = 1 with the doctor table, $4 = 1 with appointment.room.
write_allowlist() {
  local columns='id, doctor_id, patient_id, starts_at, status, created_at, updated_at, deleted_at'
  [ "$4" = 1 ] && columns="$columns, room"
  {
    printf 'version: %s\ntables:\n  appointment:\n    columns: [%s]\n    hash: [patient_id]\n' "$2" "$columns"
    [ "$3" = 1 ] && printf '  doctor:\n    columns: [id, specialty, created_at, updated_at, deleted_at]\n'
  } > "$1"
}
render() { # allowlist outdir
  mkdir -p "$2" && rm -f "$2"/*.json
  # TEN_FLAG is empty or --tenancy, so it is deliberately unquoted.
  # shellcheck disable=SC2086
  CDC_DB_HOST=postgres CDC_DB_PORT=5432 CDC_DB_NAME=appointment ANALYTICS_DB_HOST=analytics-postgres KAFKA_BOOTSTRAP=kafka:9092 \
    "$ANALYTICS/render-connector.sh" "$1" appointment appointment $TEN_FLAG --out "$2" >/dev/null
}
register() { bash "$PLATFORM/kafka/connect/register-connectors.sh" "$1"; }

expected_hash() { # text [tenant]
  python3 -I - "$HMAC_KEY" "$1" "${2:-}" <<'PY'
import base64, hashlib, hmac, sys
system_key = base64.b64decode(sys.argv[1])
text, tenant = sys.argv[2], sys.argv[3]
key = hmac.new(system_key, tenant.encode(), hashlib.sha256).digest() if tenant else system_key
print(hmac.new(key, text.encode(), hashlib.sha256).hexdigest())
PY
}

topic_text() { # every message (key and value) of the cdc topics, from the beginning
  compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 --include 'cdc\..*' \
    --from-beginning --timeout-ms 10000 --property print.key=true 2>/dev/null
}
send_kafka() { # topic key value
  printf '%s#%s\n' "$2" "$3" | compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
    --bootstrap-server kafka:9092 --topic "$1" --property parse.key=true --property 'key.separator=#' >/dev/null
}
task_state() { # connector -> "<connector state> <task states>"
  curl -sf "$CONNECT_URL/connectors/$1/status" | jq -r '[.connector.state] + [.tasks[].state] | join(" ")'
}

# --- the stack ---------------------------------------------------------------------------------------------------------
echo "==> starting the stack (project $PROJECT, tenancy=$TENANCY, $((free_kb / 1048576)) GB free)"
compose up -d postgres analytics-postgres kafka-connect >/dev/null 2>&1 || { compose up -d postgres analytics-postgres kafka-connect; die "the stack did not start"; }
until_true 120 an_true "SELECT true" || die "analytics-postgres did not come up"
until_true 120 src_q "SELECT 1" || die "the source postgres did not come up"
until_true 180 curl -sf "$CONNECT_URL/connectors" || die "kafka-connect did not answer on $CONNECT_URL"
echo "==> stack up after $((SECONDS - T0))s"

apply_raw_ddl || die "raw DDL"
create_cdc_topics || die "creating the cdc topics"
create_source || die "creating the source fixture"

write_allowlist "$WORK/allowlist-1.yaml" 1 0 0
write_allowlist "$WORK/allowlist-2.yaml" 2 0 1
write_allowlist "$WORK/allowlist-3.yaml" 2 1 1
render "$WORK/allowlist-1.yaml" "$WORK/connectors-1" || die "render-connector.sh failed"
echo "==> registering the connectors"
register "$WORK/connectors-1" || die "the connectors did not reach RUNNING"
echo "==> connectors running after $((SECONDS - T0))s"

PRIMARY_COUNT=$(( ${#SCHEMAS[@]} * 2 ))

# --- the checks --------------------------------------------------------------------------------------------------------
check_snapshot() {
  local name=snapshotReadsOnlyAllowlistedColumns denied
  until_true 90 an_true "SELECT count(*) = $PRIMARY_COUNT FROM raw.appointment_appointment" \
    || { bad $name "expected $PRIMARY_COUNT snapshot rows in raw.appointment_appointment, found $(an_q 'SELECT count(*) FROM raw.appointment_appointment' 2>&1)"; return; }
  denied=$(compose logs --no-color kafka-connect 2>&1 | grep -ci 'permission denied')
  [ "$denied" = 0 ] || { bad $name "the Connect log has $denied lines with 'permission denied'"; return; }
  pass $name
}

NEW_ID=$(python3 -c 'import uuid; print(uuid.uuid4())')
check_insert() {
  local name=insertArrivesWithin60s
  src_q "INSERT INTO $PRIMARY.appointment (id, doctor_id, patient_id, starts_at, status, reason)
         VALUES ('$NEW_ID', '$DOCTOR_1', '$PATIENT_1', '2026-12-11 09:00:00+00', 'BOOKED', '$SECRET_REASON')" >/dev/null \
    || { bad $name "the INSERT failed"; return; }
  until_true 60 an_true "SELECT count(*) = 1 FROM raw.appointment_appointment WHERE id = '$NEW_ID'" \
    && pass $name || bad $name "no raw row for $NEW_ID within 60 s"
}

check_unlisted_column() {
  local name=unlistedColumnNeverLeaves text
  an_true "SELECT NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'raw'
           AND table_name = 'appointment_appointment' AND column_name = 'reason')" \
    || { bad $name "raw.appointment_appointment has a column reason"; return; }
  text=$(topic_text)
  [ -n "$text" ] || { bad $name "the topics held no message to inspect"; return; }
  if printf '%s' "$text" | grep -q "$SECRET_REASON"; then bad $name "a topic message contains the reason text"; return; fi
  pass $name
}

check_hash() {
  local name=patientIdIsHashed stored expected
  stored=$(an_q "SELECT patient_id FROM raw.appointment_appointment WHERE id = '$NEW_ID'")
  expected=$(expected_hash "$PATIENT_1" "$TENANT_OF_PRIMARY")
  [ -n "$stored" ] && [ -n "$expected" ] || { bad $name "empty value: stored '$stored', expected '$expected'"; return; }
  [ "$stored" = "$expected" ] || { bad $name "stored $stored, expected $expected"; return; }
  [ "$stored" != "$PATIENT_1" ] || { bad $name "the raw patient_id is the source id"; return; }
  pass $name
}

check_update() {
  local name=updateArrives
  src_q "UPDATE $PRIMARY.appointment SET status = 'CONFIRMED', updated_at = now() WHERE id = '$NEW_ID'" >/dev/null
  until_true 60 an_true "SELECT status = 'CONFIRMED' FROM raw.appointment_appointment WHERE id = '$NEW_ID'" \
    && pass $name || bad $name "status did not change to CONFIRMED within 60 s"
}

check_soft_delete() {
  local name=softDeleteKeepsRow
  src_q "UPDATE $PRIMARY.appointment SET deleted_at = now(), updated_at = now() WHERE id = '$NEW_ID'" >/dev/null
  until_true 60 an_true "SELECT deleted_at IS NOT NULL FROM raw.appointment_appointment WHERE id = '$NEW_ID'" \
    && pass $name || bad $name "the raw row has no deleted_at after 60 s (or is gone)"
}

check_hard_delete() {
  local name=hardDeleteKeepsStoredValues id before after
  id=$(python3 -c 'import uuid; print(uuid.uuid4())')
  src_q "INSERT INTO $PRIMARY.appointment (id, doctor_id, patient_id, starts_at, status)
         VALUES ('$id', '$DOCTOR_2', '$PATIENT_2', '2026-12-12 15:30:00+00', 'BOOKED')" >/dev/null
  until_true 60 an_true "SELECT count(*) = 1 FROM raw.appointment_appointment WHERE id = '$id'" \
    || { bad $name "the row to delete never arrived"; return; }
  before=$(an_q "SELECT doctor_id || '|' || starts_at FROM raw.appointment_appointment WHERE id = '$id'")
  src_q "DELETE FROM $PRIMARY.appointment WHERE id = '$id'" >/dev/null
  until_true 60 an_true "SELECT __deleted FROM raw.appointment_appointment WHERE id = '$id'" \
    || { bad $name "__deleted never became true (state: $(an_q "SELECT row(a.*) FROM raw.appointment_appointment a WHERE id = '$id'" 2>&1))"; return; }
  after=$(an_q "SELECT doctor_id || '|' || starts_at FROM raw.appointment_appointment WHERE id = '$id'")
  [ "$before" = "$after" ] && pass $name || bad $name "stored values changed: '$before' became '$after'"
}

check_heartbeat() {
  local name=heartbeatFlows
  until_true 90 an_true "SELECT beat_at > now() - interval '90 seconds' FROM raw.appointment_cdc_heartbeat WHERE id = 'main'" \
    && pass $name || bad $name "raw.appointment_cdc_heartbeat has no beat_at within 90 s of now"
}

check_added_column() {
  local name=addedSourceColumnBecomesNullableRawColumn schema nullable attempt
  for schema in "${SCHEMAS[@]}"; do
    src_q "ALTER TABLE $schema.appointment ADD COLUMN room varchar(16)" >/dev/null || { bad $name "ALTER TABLE failed"; return; }
  done
  publication_sql 0 1 | src || { bad $name "the publication update failed"; return; }
  render "$WORK/allowlist-2.yaml" "$WORK/connectors-2" && register "$WORK/connectors-2" >/dev/null \
    || { bad $name "re-registering the v2 connectors failed"; return; }
  # The old task may still run when register-connectors.sh sees RUNNING, and would read an update without the new column; so the
  # update is repeated (at most 6 times, 15 s apart) until the value shows.
  for attempt in 1 2 3 4 5 6; do
    src_q "UPDATE $PRIMARY.appointment SET room = 'R-101', updated_at = now() WHERE id = '$NEW_ID'" >/dev/null
    until_true 15 an_true "SELECT room = 'R-101' FROM raw.appointment_appointment WHERE id = '$NEW_ID'" && break
  done
  an_true "SELECT room = 'R-101' FROM raw.appointment_appointment WHERE id = '$NEW_ID'" \
    || { bad $name "raw.appointment_appointment has no room value after 90 s"; return; }
  nullable=$(an_q "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'raw'
                   AND table_name = 'appointment_appointment' AND column_name = 'room'")
  [ "$nullable" = YES ] && pass $name || bad $name "room is not nullable (is_nullable = '$nullable')"
}

check_sink_cannot_create() {
  local name=sinkCannotCreateTables sink=analytics-sink-appointment config trace denied
  config=$(curl -sf "$CONNECT_URL/connectors/$sink/config") || { bad $name "cannot read the sink config"; return; }
  create_topic cdc.appointment.unknown 1 cleanup.policy=delete || { bad $name "cannot create the topic"; return; }
  send_kafka cdc.appointment.unknown \
    '{"schema":{"type":"struct","fields":[{"type":"string","field":"id","optional":false}],"optional":false},"payload":{"id":"x"}}' \
    '{"schema":{"type":"struct","fields":[{"type":"string","field":"id","optional":false},{"type":"string","field":"name","optional":true}],"optional":false},"payload":{"id":"x","name":"y"}}'
  printf '%s' "$config" | jq '.topics += ",cdc.appointment.unknown"' \
    | curl -sf -X PUT -H 'Content-Type: application/json' --data @- "$CONNECT_URL/connectors/$sink/config" >/dev/null \
    || { bad $name "cannot add the unknown topic to the sink"; return; }
  until_true 90 bash -c "[ \"\$(curl -sf '$CONNECT_URL/connectors/$sink/status' | jq -r '.tasks[0].state')\" = FAILED ]" \
    || { bad $name "the sink task did not fail (state: $(task_state $sink))"; return; }
  # The sink's CREATE TABLE is refused with "permission denied for schema raw" (a WARN in Connect's log); it then tries to
  # alter the table, finds none, and the task ends FAILED ("Could not find table"), so the table must not exist.
  denied=$(compose logs --no-color kafka-connect 2>&1 | grep -c 'permission denied for schema raw')
  trace=$(curl -sf "$CONNECT_URL/connectors/$sink/status" | jq -r '.tasks[0].trace // ""')
  an_true "SELECT to_regclass('raw.appointment_unknown') IS NULL" || { bad $name "the sink created raw.appointment_unknown"; return; }
  # The cleanup: the original config (without the topic), the topic gone, the task restarted.
  printf '%s' "$config" | curl -sf -X PUT -H 'Content-Type: application/json' --data @- "$CONNECT_URL/connectors/$sink/config" >/dev/null
  compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --delete --topic cdc.appointment.unknown >/dev/null 2>&1
  curl -sf -X POST "$CONNECT_URL/connectors/$sink/restart?includeTasks=true&onlyFailed=true" >/dev/null 2>&1
  until_true 90 bash -c "[ \"\$(curl -sf '$CONNECT_URL/connectors/$sink/status' | jq -r '.tasks[0].state')\" = RUNNING ]" \
    || { bad $name "the sink did not return to RUNNING after the cleanup (state: $(task_state $sink))"; return; }
  [ "$denied" -gt 0 ] || { bad $name "the task failed, but Connect's log has no 'permission denied for schema raw': ${trace:0:300}"; return; }
  pass $name
}

check_incremental_snapshot() {
  local name=incrementalSnapshotViaKafkaSignal schema collections="" source=analytics-source-appointment before after
  publication_sql 1 1 | src || { bad $name "the publication update failed"; return; }
  create_topic cdc.appointment.doctor 6 >/dev/null 2>&1
  render "$WORK/allowlist-3.yaml" "$WORK/connectors-3" && register "$WORK/connectors-3" >/dev/null \
    || { bad $name "re-registering the connectors with the doctor table failed"; return; }
  # register returns when it sees the old task RUNNING; wait until the task runs the NEW config (doctor in table.include.list).
  until_true 120 bash -c "curl -sf '$CONNECT_URL/connectors/$source/tasks' | jq -e '.[0].config[\"table.include.list\"] | contains(\"doctor\")' \
      && [ \"\$(curl -sf '$CONNECT_URL/connectors/$source/status' | jq -r '.tasks[0].state')\" = RUNNING ]" \
    || { bad $name "the source task never took the config with the doctor table"; return; }
  # Adding the table to the publication and the connector copies nothing by itself: only the signal does. Settle, then prove it.
  sleep 10
  an_true "SELECT count(*) = 0 FROM raw.appointment_doctor" || { bad $name "doctor rows arrived before the signal (a full snapshot?)"; return; }
  before=$(an_q "SELECT max(__ingested_at) FROM raw.appointment_appointment")
  for schema in "${SCHEMAS[@]}"; do collections="$collections\"$schema.doctor\","; done
  send_kafka cdc.signal.appointment appointment \
    "{\"type\":\"execute-snapshot\",\"data\":{\"data-collections\":[${collections%,}],\"type\":\"INCREMENTAL\"}}"
  until_true 90 an_true "SELECT count(*) = $PRIMARY_COUNT FROM raw.appointment_doctor" \
    || { bad $name "raw.appointment_doctor has $(an_q 'SELECT count(*) FROM raw.appointment_doctor' 2>&1) of $PRIMARY_COUNT rows 90 s after the signal"; return; }
  compose logs --no-color kafka-connect 2>&1 | grep "Requested 'INCREMENTAL' snapshot" | grep -q doctor \
    || { bad $name "Connect's log has no \"Requested 'INCREMENTAL' snapshot\" line naming the doctor table"; return; }
  after=$(an_q "SELECT max(__ingested_at) FROM raw.appointment_appointment")
  [ "$before" = "$after" ] && pass $name || bad $name "appointment rows were ingested again (max __ingested_at '$before' became '$after'): a full snapshot ran"
}

check_slot_cap() {
  local name=slotCapIsSet value
  value=$(src_q "SHOW max_slot_wal_keep_size")
  [ "$value" = 1GB ] && pass $name || bad $name "max_slot_wal_keep_size is '$value'"
}

check_tenant_columns() {
  local name=tenantIdOnKeyAndValue other=t_north_east other_id keys
  other_id=$(python3 -c 'import uuid; print(uuid.uuid4())')
  src_q "INSERT INTO $other.appointment (id, doctor_id, patient_id, starts_at, status)
         VALUES ('$other_id', '$DOCTOR_1', '$PATIENT_1', '2026-12-13 09:00:00+00', 'BOOKED')" >/dev/null
  until_true 60 an_true "SELECT count(*) = 1 FROM raw.appointment_appointment WHERE id = '$other_id' AND tenant_id = 'north-east'" \
    || { bad $name "the north-east row did not arrive with tenant_id north-east"; return; }
  an_true "SELECT count(DISTINCT tenant_id) = 2 FROM raw.appointment_appointment WHERE tenant_id IN ('acme', 'north-east')" \
    || { bad $name "raw.appointment_appointment does not hold both tenants"; return; }
  # The key of a topic message carries tenant_id as well as the value.
  keys=$(topic_text | cut -f1 | grep -c '"payload":{"tenant_id"' || true)
  [ "${keys:-0}" -gt 0 ] || { bad $name "no topic message has tenant_id in its key"; return; }
  OTHER_ID=$other_id
  pass $name
}

check_tenant_hashes() {
  local name=tenantHashesDiffer acme north
  acme=$(an_q "SELECT patient_id FROM raw.appointment_appointment WHERE id = '$NEW_ID' AND tenant_id = 'acme'")
  north=$(an_q "SELECT patient_id FROM raw.appointment_appointment WHERE id = '$OTHER_ID' AND tenant_id = 'north-east'")
  [ -n "$acme" ] && [ -n "$north" ] && [ "$acme" != "$north" ] || { bad $name "acme '$acme' and north-east '$north' do not differ"; return; }
  [ "$north" = "$(expected_hash "$PATIENT_1" north-east)" ] || { bad $name "the north-east hash is not the per-tenant vector"; return; }
  pass $name
}

OTHER_ID=""
check_snapshot
check_insert
check_unlisted_column
check_hash
check_update
check_soft_delete
check_hard_delete
check_heartbeat
check_added_column
check_sink_cannot_create
check_incremental_snapshot
check_slot_cap
if [ $TENANCY -eq 1 ]; then
  check_tenant_columns
  check_tenant_hashes
fi

echo "==> $OKS ok, $FAILS failed, $((SECONDS - T0))s"
[ $FAILS -eq 0 ]
