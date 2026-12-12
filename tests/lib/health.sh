# shellcheck shell=bash
# The smokes' one health check (F-62). Source it, then pipe a /actuator/health body to health_up.
#
# Succeeds only when the TOP-LEVEL "status" of a /actuator/health body (stdin) is UP: a nested component's
# "status":"UP" in a DOWN answer does not count.
health_up() {
  python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status") == "UP" else 1)' 2>/dev/null
}
