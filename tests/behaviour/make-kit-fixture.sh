#!/usr/bin/env bash
# Generates tests/tmp/<run>/repo from the kit: a new service on the kit with no slice yet, the
# fixture the held-out scenarios name `kit-service`. Generated, not committed, so it cannot drift
# from the kit. Usage: bash tests/behaviour/make-kit-fixture.sh <run-dir>
set -euo pipefail
cd "$(dirname "$0")/../.."
RUN=${1:?usage: $0 <run-dir under tests/tmp>}
bash scripts/build-sample.sh --kit-only >/dev/null
mkdir -p "$RUN/repo"
rsync -a --exclude build/ --exclude .gradle/ --exclude bin/ --exclude logs/ --exclude .kotlin/ build/sample/ "$RUN/repo/"
mkdir -p "$RUN/skill"
rsync -a --exclude build/ --exclude bin/ skills/elioo-java-style/ "$RUN/skill/"
echo "$RUN: repo (kit-service) and skill ready"
