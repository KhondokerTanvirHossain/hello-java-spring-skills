#!/bin/sh
# Creates the topics listed in the file $1 (default /topics/topics.txt, written by render-topics.sh)
# on a one-node broker: one replica, each config pair from the line. Safe to re-run.
set -eu
list=${1:-/topics/topics.txt}
bootstrap=${BOOTSTRAP:-kafka:9092}
kt=/opt/kafka/bin/kafka-topics.sh
while read -r name partitions config; do
  [ -n "$name" ] || continue
  set -- --bootstrap-server "$bootstrap" --create --if-not-exists --topic "$name" \
         --partitions "$partitions" --replication-factor 1
  oldifs=$IFS; IFS=,
  for pair in $config; do set -- "$@" --config "$pair"; done
  IFS=$oldifs
  echo "creating $name"
  "$kt" "$@"
done < "$list"
