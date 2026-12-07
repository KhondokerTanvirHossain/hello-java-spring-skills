#!/bin/sh
# Renders every KafkaTopic under $1 (default /topics) to one line each:
#   <name> <partitions> <key=value,key=value,...>
# Runs inside the mikefarah/yq image (entrypoint overridden). A one-node broker cannot hold three
# replicas, so min.insync.replicas becomes 1 here (replicas become 1 in create-topics.sh), the same
# override strimzi/one-node applies. Every other setting is read from the file as it is.
set -eu
dir=${1:-/topics}
for f in "$dir"/*.yaml; do
  yq '.spec.topicName + " " + (.spec.partitions | tostring) + " " +
      ((.spec.config // {}) | .["min.insync.replicas"] = 1 | to_entries | map(.key + "=" + (.value | tostring)) | join(","))' "$f"
done
