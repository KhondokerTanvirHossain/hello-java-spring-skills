#!/usr/bin/env bash
# Renders the Debezium source and sink connectors of a service from its analytics allowlist.
# Usage: render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>]
#                            [--format json|strimzi] [--out <dir>]
# Environment: CDC_DB_HOST, CDC_DB_PORT, CDC_DB_NAME, ANALYTICS_DB_HOST, KAFKA_BOOTSTRAP, K8S_NAMESPACE, CDC_SLOT_FAILOVER
# (README.md, "Rendering the connectors"); with --database <alias> other than main, CDC_DB_HOST and CDC_DB_NAME are required.
# Exit 2 on a refused input: a name outside the platform's rules, or an alias without its own database's host and name.
set -euo pipefail
if ! command -v python3 >/dev/null 2>&1 || ! python3 -I -c 'import yaml' >/dev/null 2>&1; then
  echo "needs python3 with PyYAML" >&2
  exit 2
fi
exec python3 -I "$(dirname "$0")/render_connector.py" "$@"
