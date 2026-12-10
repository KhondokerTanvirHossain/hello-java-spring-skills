#!/usr/bin/env bash
# The one prerequisite of a demo's `docker compose up` (P49): builds every image its docker-compose.yml runs and
# compose cannot build by itself, with the tags that file names.
#
# The gateway, the flags server, the audit service and the tenant registry build from a laid-out copy that holds the
# Gradle wrapper (their Dockerfiles say so), so their own scripts build them: build-gateway.sh --image,
# build-flags-server.sh --image, build-audit.sh --image and build-tenant-registry.sh --image (no tests: the scripts'
# other modes prove them). The tenant registry runs only in the tenancy overlay (docker-compose.tenancy.yml), so its image
# is built only when asked: BUILD_TENANT_REGISTRY=1 (tests/tenancy/up.sh sets it; the plain smoke and a plain
# `docker compose up` do not need it). The Kafka Connect image (analytics pipeline, P52) builds from
# build-connect-image.sh. The demo's three services (appointment, reporting, analytics) and the Keycloak one-shots' image
# (kcadm.sh with jq) build through compose itself.
#
# Usage: bash scripts/build-demo-images.sh <demo dir>        (demo or demo-servlet)
# Tags, each from the environment as docker-compose.yml reads it:
#   GATEWAY_IMAGE (elioo-gateway:local), FLAGS_SERVER_IMAGE (elioo-flags-server:local),
#   AUDIT_IMAGE (elioo-audit:local), IMAGE (appointment:local), REPORTING_IMAGE (reporting:local),
#   ANALYTICS_IMAGE (analytics:local), CONNECT_IMAGE (elioo-kafka-connect:local),
#   KEYCLOAK_OVERLAY_IMAGE (elioo-keycloak-overlay:local), and with BUILD_TENANT_REGISTRY=1 TENANT_REGISTRY_IMAGE
#   (elioo-tenant-registry:local, read by docker-compose.tenancy.yml).
# Then, in the demo's directory: docker compose up -d (with tenants, after a build with BUILD_TENANT_REGISTRY=1:
# docker compose -f docker-compose.yml -f docker-compose.tenancy.yml up -d).
# Exit 0 with one "ok   ..." line per image; otherwise "FAIL demo-images: <reason>", exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Docker (Compose 2.24 or later) and, the first time, a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (the copies' wrapper is generated from it, as build-sample.sh does). No local Java build.
set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD

[ $# -eq 1 ] || { echo "usage: $0 <demo dir (demo or demo-servlet)>" >&2; exit 2; }
DEMO=$1
case $DEMO in /*) ;; *) DEMO=$REPO/$DEMO ;; esac
DEMO=${DEMO%/}
[ -f "$DEMO/docker-compose.yml" ] && [ -f "$DEMO/Dockerfile" ] \
  || { echo "usage: $0 <demo dir (with Dockerfile and docker-compose.yml)>" >&2; exit 2; }

fail() { echo "FAIL demo-images: $1"; exit 1; }
free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
[ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the images"

export GATEWAY_IMAGE=${GATEWAY_IMAGE:-elioo-gateway:local}
export FLAGS_SERVER_IMAGE=${FLAGS_SERVER_IMAGE:-elioo-flags-server:local}
export AUDIT_IMAGE=${AUDIT_IMAGE:-elioo-audit:local}
export IMAGE=${IMAGE:-appointment:local}
export REPORTING_IMAGE=${REPORTING_IMAGE:-reporting:local}
export ANALYTICS_IMAGE=${ANALYTICS_IMAGE:-analytics:local}
export KEYCLOAK_OVERLAY_IMAGE=${KEYCLOAK_OVERLAY_IMAGE:-elioo-keycloak-overlay:local}
if [ "${BUILD_TENANT_REGISTRY:-0}" = 1 ]; then
  export TENANT_REGISTRY_IMAGE=${TENANT_REGISTRY_IMAGE:-elioo-tenant-registry:local}
fi

bash scripts/build-gateway.sh --image "$GATEWAY_IMAGE" || fail "the gateway image"
bash scripts/build-flags-server.sh --image "$FLAGS_SERVER_IMAGE" || fail "the flags server image"
bash scripts/build-audit.sh --image "$AUDIT_IMAGE" || fail "the audit image"
if [ "${BUILD_TENANT_REGISTRY:-0}" = 1 ]; then
  bash scripts/build-tenant-registry.sh --image "$TENANT_REGISTRY_IMAGE" || fail "the tenant registry image"
fi
bash scripts/build-connect-image.sh --image "${CONNECT_IMAGE:-elioo-kafka-connect:local}" || fail "the Connect image"

LOG=$REPO/build/demo-images-logs/${DEMO##*/}.log
mkdir -p "${LOG%/*}"
: > "$LOG"
# The project name only labels the build; the tags are the environment's.
(cd "$DEMO" && docker compose build appointment reporting analytics overlay) >>"$LOG" 2>&1 || {
  tail -20 "$LOG"
  fail "compose build of appointment, reporting, analytics and the Keycloak one-shots' image (log: $LOG)"
}
echo "ok   ${DEMO##*/} images $IMAGE $REPORTING_IMAGE $ANALYTICS_IMAGE $KEYCLOAK_OVERLAY_IMAGE"
