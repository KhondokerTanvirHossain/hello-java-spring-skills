# shellcheck shell=bash
# The platform smokes' one auth helper (P49, F10). Tokens: an access token for a demo user (demo/keycloak/seed.sh:
# patient1, doctor1, admin1, auditor1) from Keycloak's direct grant, through the conformance test client the
# overlay made (demo-api-conformance, platform/keycloak/demo.env). The token's iss is Keycloak's public address
# (KC_HOSTNAME, the gateway's auth host) whatever address asked for it, so a service in the same compose project
# accepts it with or without the gateway in front.
#
# Source it after defining compose() (the smoke's docker compose, with its project and files), then:
#   demo_token_init    reads the client's secret with kcadm.sh inside the keycloak container (as conformance.sh
#                      reads secrets: from Keycloak, never from a file); call it once Keycloak and the overlay are up
#   demo_token USER    prints a fresh access token for USER (tokens live 5 minutes: ask for one per call)
# Environment: KEYCLOAK_PORT (Keycloak's host port; the token endpoint is http://localhost:$KEYCLOAK_PORT/...),
#   DEMO_USER_PASSWORD (default Demo-Local-Pass-1, as docker-compose.yml), DEMO_TOKEN_URL (another token
#   endpoint, such as the gateway's auth host) and DEMO_TOKEN_RESOLVE (a curl --resolve entry for it),
#   DEMO_REALM (default demo: the realm whose conformance client demo_token_init reads and whose token endpoint is
#   the default URL; t-acme for a tenant realm of docker-compose.tenancy.yml) and DEMO_TOKEN_SCOPE (default openid;
#   "openid organization" for an organization member's tenant claims).
# The secret and the password reach curl on its standard input (a -K config), never its command line.
#
# Sign-in through Keycloak's own login form (the gateway's web sign-in, the audit console's):
#   demo_form_action              prints the action of Keycloak's login form, from the page on stdin
#   demo_kc_cookies HEADERS JAR   adds Keycloak's cookies, from curl -D HEADERS, to the cookie jar JAR
# Keycloak marks its cookies Secure on a *.localhost address (a browser counts it as a secure context), and curl
# drops a Secure cookie that arrives over plain HTTP from any host but localhost itself; a browser keeps them.
# demo_kc_cookies keeps them for curl: each Set-Cookie with a path under /realms/ goes into the jar for
# DEMO_KC_COOKIE_HOST (default auth.localhost) without the Secure flag.

DEMO_CONFORMANCE_CLIENT=${DEMO_CONFORMANCE_CLIENT:-demo-api-conformance}
DEMO_TOKEN_SECRET=""

demo_token_init() {
  local cfg=/tmp/demo-token-kcadm.config
  compose exec -T keycloak /opt/keycloak/bin/kcadm.sh config credentials --server http://localhost:8080 \
    --realm master --user admin --password admin --config "$cfg" >/dev/null 2>&1 || return 1
  DEMO_TOKEN_SECRET=$(compose exec -T keycloak /opt/keycloak/bin/kcadm.sh get clients -r "${DEMO_REALM:-demo}" \
    -q "clientId=$DEMO_CONFORMANCE_CLIENT" --fields secret --format csv --noquotes --config "$cfg" 2>/dev/null \
    | tr -d '\r\n')
  [ -n "$DEMO_TOKEN_SECRET" ]
}

# demo_token_answer USER: the token endpoint's whole JSON answer (empty on a transport error).
demo_token_answer() {
  local url=${DEMO_TOKEN_URL:-http://localhost:${KEYCLOAK_PORT:?}/realms/${DEMO_REALM:-demo}/protocol/openid-connect/token}
  local args=(-s -X POST "$url" -K -)
  [ -z "${DEMO_TOKEN_RESOLVE:-}" ] || args+=(--resolve "$DEMO_TOKEN_RESOLVE")
  # A curl config on stdin; a double quote or backslash in a value is escaped for it.
  esc() { printf '%s' "$1" | sed 's/[\\"]/\\&/g'; }
  printf 'data-urlencode = "grant_type=password"\ndata-urlencode = "scope=%s"\ndata-urlencode = "client_id=%s"\ndata-urlencode = "client_secret=%s"\ndata-urlencode = "username=%s"\ndata-urlencode = "password=%s"\n' \
    "$(esc "${DEMO_TOKEN_SCOPE:-openid}")" "$(esc "$DEMO_CONFORMANCE_CLIENT")" "$(esc "$DEMO_TOKEN_SECRET")" "$(esc "$1")" \
    "$(esc "${DEMO_USER_PASSWORD:-Demo-Local-Pass-1}")" | curl "${args[@]}" || true
}

demo_token() {
  demo_token_answer "$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])' 2>/dev/null
}

demo_form_action() {
  python3 -c '
import html, re, sys
tag = re.search(r"<form\b[^>]*\bid=\"kc-form-login\"[^>]*>", sys.stdin.read())
url = re.search(r"\baction=\"([^\"]+)\"", tag.group(0)) if tag else None
print(html.unescape(url.group(1)) if url else "")'
}

demo_kc_cookies() {
  python3 - "$1" "$2" "${DEMO_KC_COOKIE_HOST:-auth.localhost}" <<'PY'
import sys
headers, jar, host = sys.argv[1:4]
lines = []
for line in open(headers, encoding="latin-1"):
    if not line.lower().startswith("set-cookie:"):
        continue
    parts = [p.strip() for p in line.split(":", 1)[1].strip().split(";")]
    name, _, value = parts[0].partition("=")
    attrs = {p.split("=", 1)[0].lower(): (p.split("=", 1)[1] if "=" in p else "") for p in parts[1:]}
    path = attrs.get("path", "/")
    if not path.startswith("/realms/") or attrs.get("max-age") == "0":
        continue
    lines.append("\t".join([host, "FALSE", path, "FALSE", "0", name, value]))
with open(jar, "a") as out:
    out.write("".join(l + "\n" for l in lines))
PY
}
