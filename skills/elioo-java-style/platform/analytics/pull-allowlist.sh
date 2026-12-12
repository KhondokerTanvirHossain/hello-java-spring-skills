#!/usr/bin/env bash
# Pulls a source service's published allowlist into the analytics service (P52, A§6a): copies it to
# <analytics resources dir>/analytics/allowlists/<service>.v<version>.yaml, the version read from the file, and prints the
# sources.yaml lines to add. A copy at the same version that differs from the source's file is refused: a published version
# never changes, so the source must raise its version first.
# Usage: pull-allowlist.sh <source allowlist> <analytics resources dir> <service>
#   e.g. pull-allowlist.sh ../appointment/src/main/resources/analytics/allowlist.yaml src/main/resources appointment
# Exit 0 on success; usage errors and refusals exit 2; any other failure (a mkdir or cp that fails) exits 1.
set -euo pipefail
[ $# -eq 3 ] || { echo "usage: $0 <source allowlist> <analytics resources dir> <service>" >&2; exit 2; }
SOURCE=$1
RESOURCES=$2
SERVICE=$3
[ -f "$SOURCE" ] || { echo "no such allowlist: $SOURCE" >&2; exit 2; }
[ -d "$RESOURCES" ] || { echo "no such directory: $RESOURCES" >&2; exit 2; }
case $SERVICE in
  [a-z]*) ;;
  *) echo "service must start with a lowercase letter: $SERVICE" >&2; exit 2 ;;
esac
case $SERVICE in
  *[!a-z0-9-]*) echo "service may hold only a-z, 0-9 and -: $SERVICE" >&2; exit 2 ;;
esac
command -v python3 >/dev/null 2>&1 && python3 -I -c 'import yaml' >/dev/null 2>&1 || { echo "needs python3 with PyYAML" >&2; exit 2; }

VERSION=$(python3 -I -c '
import sys, yaml
with open(sys.argv[1], encoding="utf-8") as f:
    doc = yaml.safe_load(f) or {}
version = doc.get("version")
if isinstance(version, bool) or not isinstance(version, int) or version < 1:
    sys.exit("allowlist has no integer version >= 1: " + sys.argv[1])
print(version)
' "$SOURCE") || exit 2

DEST_DIR=$RESOURCES/analytics/allowlists
DEST=$DEST_DIR/$SERVICE.v$VERSION.yaml
if [ -f "$DEST" ] && ! cmp -s "$SOURCE" "$DEST"; then
  echo "refused: $DEST exists and differs from $SOURCE; a published version never changes, so raise the version in the source" >&2
  exit 2
fi
mkdir -p "$DEST_DIR"
cp "$SOURCE" "$DEST"

echo "copied $SOURCE to $DEST (version $VERSION)"
echo "in analytics/sources.yaml, under sources:, set (add $VERSION to accepts, keep the older versions this service still reads):"
echo "  $SERVICE:"
echo "    context: <the raw tables' prefix>"
echo "    accepts: [$VERSION]"
echo "    copy: analytics/allowlists/$SERVICE.v$VERSION.yaml"
echo "    published: \"\""
