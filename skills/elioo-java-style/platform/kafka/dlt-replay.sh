#!/usr/bin/env bash
# Copies the records of a dead-letter topic back to its source topic, once the cause is fixed.
#   dlt-replay.sh <dead-letter-topic> [--key <id>] [--yes] [--bootstrap <host:port>]
# The dead-letter topic is <consumer>.dlt.<source topic>; the source topic is what follows ".dlt.".
# Needs the Kafka command-line tools on PATH or in KAFKA_BIN (default /opt/kafka/bin), and a
# reachable broker; for a secured cluster pass the client properties in KAFKA_CLIENT_PROPERTIES.
# Exit codes: 0 replayed, 1 failure or a record that cannot be copied exactly, 2 refused (compacted
# source topic without --key and --yes).
# Only the original record is replayed: key, value (a tombstone stays a tombstone) and its own headers
# (ce_*, content-type, traceparent, baggage). The dead-letter bookkeeping headers (kafka_dlt-*, some
# binary) are dropped. The console tools print records as text, so separators of three control
# characters are used on both sides; a record that contains one, a newline, or a header that is not
# plain text is refused, never copied corrupted. Nothing is written unless every record passes.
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

# I1: the policy must be read, never assumed. A failed describe (wrong bootstrap, no DescribeConfigs
# ACL, unknown topic) stops here instead of letting the replay go ahead.
cfg=$("$bin/kafka-configs.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} \
  --entity-type topics --entity-name "$source_topic" --describe --all 2>&1) \
  || { echo "cannot read cleanup.policy of $source_topic" >&2; printf '%s\n' "$cfg" | tail -3 >&2; exit 1; }
policy=$(printf '%s\n' "$cfg" | grep -o 'cleanup.policy=[a-z,]*' | head -1 || true)
[ -n "$policy" ] || { echo "cannot read cleanup.policy of $source_topic" >&2; exit 1; }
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
"$bin/kafka-topics.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} --describe --topic "$dlt" > /dev/null \
  || { echo "cannot read dead-letter topic $dlt" >&2; exit 1; }

# Record layout on the wire: <headers> KS <key> KS <value> RS; headers joined by HS, each name:value.
HS=$'\x1f\x1e\x1d'; KS=$'\x1d\x1e\x1f'; RS=$'\x1e\x1d\x1f'; NUL_MARK=$'\x1d\x1f\x1eNULL'
errs=$(mktemp); trap 'rm -f "$errs"' EXIT
# A consumer that ends by timeout exits 0 and prints one TimeoutException; anything else is an error.
raw=$("$bin/kafka-console-consumer.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} \
  --topic "$dlt" --from-beginning --timeout-ms 10000 \
  --formatter-property print.key=true --formatter-property print.headers=true --formatter-property print.timestamp=false \
  --formatter-property "key.separator=$KS" --formatter-property "headers.separator=$HS" \
  --formatter-property "line.separator=$RS" --formatter-property "null.literal=$NUL_MARK" 2> "$errs" | tr -d '\000') \
  || { echo "reading $dlt failed" >&2; cat "$errs" >&2; exit 1; }
other=$(grep -E 'ERROR|Exception' "$errs" | grep -vE 'Error processing message, terminating consumer process|errors\.TimeoutException$' || true)
[ -z "$other" ] || { echo "reading $dlt failed:" >&2; printf '%s\n' "$other" >&2; exit 1; }

refuse() { echo "refused: dead letter #$n of $dlt $1; nothing was replayed" >&2; exit 1; }
out=$(mktemp); trap 'rm -f "$errs" "$out"' EXIT
rest=$raw; n=0; kinds=(); lines=()
while [ -n "$rest" ]; do
  rec=${rest%%"$RS"*}
  if [[ $rest == *"$RS"* ]]; then rest=${rest#*"$RS"}; else rest=""; fi
  rec=${rec#$'\n'}
  [ -n "$rec" ] || continue
  n=$((n+1))
  hdrs=${rec%%"$KS"*}; r2=${rec#*"$KS"}
  [[ $rec == *"$KS"* && $r2 == *"$KS"* ]] || refuse "has no key and value fields (a separator or newline inside a header?)"
  k=${r2%%"$KS"*}; v=${r2#*"$KS"}
  [[ $v != *"$KS"* ]] || refuse "contains a separator in its value"
  [[ $k != *$'\n'* && $v != *$'\n'* && $k != *$'\r'* && $v != *$'\r'* ]] || refuse "has a newline in its key or value"
  [[ $k != *"$HS"* && $k != *"$RS"* && $v != *"$HS"* && $v != *"$RS"* ]] || refuse "contains a separator in its key or value"
  [ -z "$key" ] || [ "$k" = "$key" ] || continue
  kept=""
  if [ "$hdrs" != "NO_HEADERS" ]; then
    hrest=$hdrs
    while :; do
      if [[ $hrest == *"$HS"* ]]; then h=${hrest%%"$HS"*}; hrest=${hrest#*"$HS"}; more=1; else h=$hrest; more=0; fi
      [[ $h == *:* ]] || refuse "has a header that is not name:value"
      hn=${h%%:*}; hv=${h#*:}
      [[ $hn =~ ^[A-Za-z0-9_.-]+$ ]] || refuse "has an unreadable header name"
      if [[ $hn != kafka_dlt-* ]]; then
        [[ ! $hv =~ [[:cntrl:]] ]] || refuse "has a non-text value in header $hn"
        [ "$hv" != "$NUL_MARK" ] || refuse "has a null value in header $hn"
        kept=${kept:+$kept$HS}$hn:$hv
      fi
      [ "$more" -eq 1 ] || break
    done
  fi
  # The newest dead letter of a key replaces the earlier ones; without --key every record is kept.
  if [ -n "$key" ]; then kinds=(); lines=(); fi
  if [ -n "$kept" ]; then kinds+=(h); lines+=("$kept$KS$k$KS$v"); else kinds+=(n); lines+=("$k$KS$v"); fi
done
count=${#lines[@]}
[ "$count" -gt 0 ] || { echo "no records to replay from $dlt" >&2; exit 1; }

# The console producer cannot read an empty header section, so records without headers go in their own
# run; runs are sent in order, so the order of the dead letters is kept.
send() {
  "$bin/kafka-console-producer.sh" --bootstrap-server "$bootstrap" ${client[@]+"${client[@]}"} --topic "$source_topic" \
    --reader-property parse.key=true --reader-property "parse.headers=$1" \
    --reader-property "key.separator=$KS" --reader-property "headers.delimiter=$KS" \
    --reader-property "headers.separator=$HS" --reader-property headers.key.separator=: \
    --reader-property "null.marker=$NUL_MARK" < "$out" > /dev/null
}
run=""; : > "$out"
for i in "${!lines[@]}"; do
  if [ -n "$run" ] && [ "${kinds[$i]}" != "$run" ]; then
    send "$([ "$run" = h ] && echo true || echo false)"; : > "$out"
  fi
  run=${kinds[$i]}; printf '%s\n' "${lines[$i]}" >> "$out"
done
send "$([ "$run" = h ] && echo true || echo false)"
echo "replayed $count record(s) from $dlt to $source_topic"
