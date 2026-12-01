#!/usr/bin/env bash
# Generates tests/tmp/<run>/repo from the kit: a new service on the kit with no slice yet, the
# fixture the held-out scenarios name `kit-service`. Generated, not committed, so it cannot drift
# from the kit. Usage: bash tests/behaviour/make-kit-fixture.sh <run-dir> [reactive|servlet]
# (the stack defaults to reactive).
set -euo pipefail
cd "$(dirname "$0")/../.."
RUN=${1:?usage: $0 <run-dir under tests/tmp> [reactive|servlet]}
STACK=${2:-reactive}
case $STACK in reactive|servlet) ;; *) echo "usage: $0 <run-dir> [reactive|servlet]" >&2; exit 2 ;; esac
out=$(bash scripts/build-sample.sh --stack "$STACK" --kit-only) || { echo "$out" >&2; exit 1; }
mkdir -p "$RUN/repo"
rsync -a --exclude build/ --exclude .gradle/ --exclude bin/ --exclude logs/ --exclude .kotlin/ build/sample/ "$RUN/repo/"
# The sample has no CLAUDE.md; a real kit-service records its stack on its own line (SKILL.md, stack detection).
[ -e "$RUN/repo/CLAUDE.md" ] || printf '# kit-service\n\nelioo stack: %s\n' "$STACK" > "$RUN/repo/CLAUDE.md"
mkdir -p "$RUN/skill"
rsync -a --exclude build/ --exclude bin/ skills/elioo-java-style/ "$RUN/skill/"
echo "$RUN: repo (kit-service, $STACK) and skill ready"
