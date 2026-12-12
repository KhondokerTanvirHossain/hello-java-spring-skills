#!/usr/bin/env bash
# Renders the Debezium source and sink connectors of a service from its analytics allowlist.
# Usage: render-connector.sh <allowlist> <service> <context> [--tenancy] [--database <alias>]
#                            [--format json|strimzi] [--out <dir>]
set -euo pipefail
if ! command -v python3 >/dev/null 2>&1 || ! python3 -I -c 'import yaml' >/dev/null 2>&1; then
  echo "needs python3 with PyYAML" >&2
  exit 2
fi
exec python3 -I "$(dirname "$0")/render_connector.py" "$@"
