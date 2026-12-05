#!/usr/bin/env bash
# Copies the records of a dead-letter topic back to its source topic, once the cause is fixed.
#   dlt-replay.sh <dead-letter-topic> [--key <id>] [--yes] [--bootstrap <host:port>]
# The dead-letter topic is <consumer>.dlt.<source topic>; the source topic is what follows ".dlt.".
# Needs the Kafka command-line tools on PATH or in KAFKA_BIN (default /opt/kafka/bin), and a
# reachable broker; for a secured cluster pass the client properties in KAFKA_CLIENT_PROPERTIES.
# Exit codes: 0 replayed, 1 failure, 2 refused (compacted source topic without --key and --yes).
set -euo pipefail

usage() { echo "usage: $0 <dead-letter-topic> [--key <id>] [--yes] [--bootstrap <host:port>]" >&2; exit 1; }

dlt=""; key=""; yes=0; bootstrap="localhost:9092"
while [ $# -gt 0 ]; do
  case $1 in
    --key) [ $# -ge 2 ] || usage; key=$2; shift 2 ;;
    --yes) yes=1; shift ;;
    --bootstrap) [ $# -ge 2 ] || usage; bootstrap=$2; shift 2 ;;
    -*) usage ;;
    *) [ -z "$dlt" ] || usage; dlt=$1; shift ;;
  esac
done
[ -n "$dlt" ] || usage
case $dlt in *.dlt.?*) ;; *) echo "not a dead-letter topic name (<consumer>.dlt.<source>): $dlt" >&2; exit 1 ;; esac
source_topic=${dlt#*.dlt.}

bin=${KAFKA_BIN:-/opt/kafka/bin}
[ -x "$bin/kafka-configs.sh" ] || bin=$(dirname "$(command -v kafka-configs.sh || echo /nonexistent/x)")
client=()
[ -z "${KAFKA_CLIENT_PROPERTIES:-}" ] || client=(--command-config "$KAFKA_CLIENT_PROPERTIES")

policy=$("$bin/kafka-configs.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} \
  --entity-type topics --entity-name "$source_topic" --describe --all | grep -o 'cleanup.policy=[a-z,]*' | head -1 || true)
case $policy in
  *compact*)
    if [ -z "$key" ] || [ "$yes" -ne 1 ]; then
      cat >&2 <<MSG
refused: $source_topic is compacted. A replayed old record becomes the newest offset of its key, so a
later rebuild would restore stale state. Republish from the owner instead (it writes the current
version): run the owning service with --elioo.messaging.republish=$source_topic.
To replay one key you have checked, pass both --key <id> and --yes.
MSG
      exit 2
    fi ;;
esac

# Records are printed as: headers <TAB> key <TAB> value (headers as name:value,name:value).
read_dlt() {
  "$bin/kafka-console-consumer.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} \
    --topic "$dlt" --from-beginning --timeout-ms 10000 \
    --formatter-property print.key=true --formatter-property print.headers=true --formatter-property print.timestamp=false \
    --formatter-property key.separator=$'\t' --formatter-property headers.separator=$'\t' --formatter-property headers.delimiter=, \
    --formatter-property headers.key.separator=: 2>/dev/null
}

if [ -n "$key" ]; then
  # The newest dead letter of that key only.
  records=$(read_dlt | awk -F'\t' -v k="$key" '$2 == k { last = $0 } END { if (last != "") print last }')
else
  records=$(read_dlt)
fi
[ -n "$records" ] || { echo "no records to replay from $dlt" >&2; exit 1; }

count=$(printf '%s\n' "$records" | grep -c .)
printf '%s\n' "$records" | "$bin/kafka-console-producer.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} \
  --topic "$source_topic" \
  --reader-property parse.key=true --reader-property parse.headers=true \
  --reader-property key.separator=$'\t' --reader-property headers.separator=$'\t' --reader-property headers.delimiter=, \
  --reader-property headers.key.separator=: > /dev/null
echo "replayed $count record(s) from $dlt to $source_topic"
